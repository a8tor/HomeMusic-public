import { equalizerApi } from '../api/equalizer';
import type { EqBand, EqPreset, EqSettings } from '../api/types';
import { STANDALONE } from './embedded';

export const EQ_FREQUENCIES = [60, 170, 310, 600, 1000, 3000, 6000, 12000, 14000, 16000] as const;
export const EQ_MIN_GAIN = -15;
export const EQ_MAX_GAIN = 15;

const flatBands = (): EqBand[] => EQ_FREQUENCIES.map((freq_hz) => ({ freq_hz, gain_db: 0 }));
const flatSettings = (): EqSettings => ({
  enabled: false,
  bands: flatBands(),
  active_preset_id: null,
});
let settings = flatSettings();
const listeners = new Set<() => void>();

export const getEqSettings = (): EqSettings => settings;
export function subscribeEqSettings(listener: () => void) {
  listeners.add(listener);
  return () => { listeners.delete(listener); };
}

function publish(next: EqSettings) {
  settings = next;
  if (graph) {
    updateGains(graph.filters);
    updateRoute(graph);
  }
  for (const listener of listeners) listener();
}

function checkedBands(bands: readonly EqBand[]): EqBand[] {
  if (bands.length !== EQ_FREQUENCIES.length || EQ_FREQUENCIES.some((freq, i) => {
    const band = bands[i];
    return band?.freq_hz !== freq || !Number.isFinite(band.gain_db)
      || band.gain_db < EQ_MIN_GAIN || band.gain_db > EQ_MAX_GAIN;
  })) throw new RangeError('Invalid equalizer bands');
  return bands.map((band) => ({ ...band }));
}

export function applyBands(bands: readonly EqBand[]) {
  publish({ ...settings, bands: checkedBands(bands), active_preset_id: null });
}

export function resetBands() {
  applyBands(flatBands());
  saveSettings();
}

export function setBandGain(freq: number, gain: number) {
  const i = EQ_FREQUENCIES.findIndex((value) => value === freq);
  if (i < 0 || !Number.isFinite(gain)) return;
  const gain_db = Math.max(EQ_MIN_GAIN, Math.min(EQ_MAX_GAIN, gain));
  if (settings.bands[i].gain_db === gain_db) return;
  const bands = [...settings.bands];
  bands[i] = { freq_hz: freq, gain_db };
  applyBands(bands);
  saveSettings(true);
}

export function setEnabled(enabled: boolean) {
  if (settings.enabled === enabled) return;
  publish({ ...settings, enabled });
  // With an active preset, a queued selection may still be applying its server-side bands.
  if (settings.active_preset_id !== null) saveSettings(false, { enabled });
  else saveSettings();
}

export function getCurrentBands(): EqBand[] {
  return settings.bands.map((band) => ({ ...band }));
}

export function applyPreset(preset: EqPreset) {
  publish({ ...settings, bands: checkedBands(preset.bands), active_preset_id: preset.id });
  saveSettings(false, { active_preset_id: preset.id });
}

// Hub settings belong to the player session, so closing a sheet does not drop a pending edit.
type EqSession = {
  account: number;
  controller: AbortController;
  revision: number;
  dirty: boolean;
  timer?: number;
  reading?: Promise<void>;
  writes: Promise<void>;
};
let session: EqSession | null = null;

export function restoreEqualizer(account: number | null) {
  if (!STANDALONE || (session?.account ?? null) === account) return;
  if (session) {
    window.clearTimeout(session.timer);
    session.controller.abort();
  }
  session = account === null ? null : {
    account, controller: new AbortController(), revision: 0, dirty: false, writes: Promise.resolve(),
  };
  publish(flatSettings());
  void refreshEqSettings();
}

export async function refreshEqSettings(): Promise<void> {
  const current = session;
  if (!current || current.dirty) return;
  if (current.reading) return current.reading;
  const { revision, controller: { signal } } = current;
  current.reading = equalizerApi.getSettings(signal).then((next) => {
    if (!signal.aborted && current.revision === revision) {
      publish({ ...next, bands: checkedBands(next.bands) });
    }
  }).catch((error: unknown) => {
    if (!signal.aborted) console.warn('Could not load equalizer settings', error);
  }).finally(() => { current.reading = undefined; });
  return current.reading;
}

function enqueue<T>(current: EqSession, run: (signal: AbortSignal) => Promise<T>): Promise<T> {
  const { signal } = current.controller;
  const write = current.writes.then(() => {
    signal.throwIfAborted();
    return run(signal);
  });
  current.writes = write.then(() => undefined, () => undefined);
  return write;
}

function saveSettings(debounce = false, changes?: Partial<EqSettings>) {
  const current = session;
  if (!current) return;
  current.dirty = true;
  const revision = ++current.revision;
  window.clearTimeout(current.timer);
  const flush = () => {
    current.timer = undefined;
    const payload = changes ?? settings;
    void enqueue(current, async (signal) => {
      // Keep queued writes in order: a newer partial update need not include earlier fields.
      const next = await equalizerApi.updateSettings(payload, signal);
      if (!signal.aborted && current.revision === revision) {
        publish({ ...next, bands: checkedBands(next.bands) });
        current.dirty = false;
      }
    }).catch((error: unknown) => {
      if (!current.controller.signal.aborted) console.warn('Could not sync equalizer settings', error);
    });
  };
  if (debounce) current.timer = window.setTimeout(flush, 500);
  else flush();
}

export async function removeEqPreset(id: number) {
  const current = session;
  if (!current) return;
  await enqueue(current, async (signal) => {
    await equalizerApi.deletePreset(id, signal);
    if (signal.aborted) return;
    // A GET started before deletion may still contain the old active preset id.
    if (current.reading && !current.dirty) current.revision++;
    if (settings.active_preset_id === id) {
      publish({ ...settings, active_preset_id: null });
      if (current.dirty) saveSettings();
    }
  });
}

// One context and filter chain for the page player. A media element can be bound only once.
type Binding = {
  source: MediaElementAudioSourceNode;
  events: AbortController;
  route?: AudioNode;
  bypass: boolean;
  waiting: boolean;
  timer?: number;
  position?: number;
  sampledAt?: number;
  advancingMs: number;
  playbackEpoch: number;
  watchdogLogged: boolean;
};
type NativeFallback = (element: HTMLAudioElement) => void;
type AudioGraph = {
  context: AudioContext;
  filters: BiquadFilterNode[];
  output: GainNode;
  element: HTMLAudioElement | null;
  binding: Binding | null;
  fallback: NativeFallback;
  waking: boolean;
  resumeLogged: boolean;
};
let graph: AudioGraph | null = null;
let graphUnavailable = false;
const attemptedSources = new WeakSet<HTMLAudioElement>();
const RECOVERY_TAG = '[hm-audio-recovery]';
const WATCHDOG_MS = 1000;
const SILENCE_MS = 4000;
const RESUME_TIMEOUT_MS = 1500;

function updateRoute({ binding, context, filters, output }: AudioGraph) {
  if (!binding) return;
  const next = binding.bypass ? context.destination : settings.enabled ? filters[0] : output;
  if (binding.route === next) return;
  binding.source.connect(next);
  if (binding.route) binding.source.disconnect(binding.route);
  binding.route = next;
}

function updateGains(filters: BiquadFilterNode[]) {
  filters.forEach((filter, i) => {
    filter.gain.value = settings.enabled ? settings.bands[i].gain_db : 0;
  });
}

export function isSameOriginAudioUrl(url: string): boolean {
  if (!url) return false;
  try { return new URL(url, location.href).origin === location.origin; }
  catch { return false; }
}

const active = (a: HTMLAudioElement) => !a.paused && !a.ended;
const flowing = (a: HTMLAudioElement, b: Binding) => active(a) && !a.seeking && !a.error && !b.waiting
  && a.readyState >= HTMLMediaElement.HAVE_FUTURE_DATA;

async function resumeContext(context: AudioContext) {
  if (context.state === 'running') return;
  if (context.state === 'closed') throw new Error('AudioContext is closed');
  let timer: number | undefined;
  try {
    await Promise.race([
      context.resume(),
      new Promise<never>((_, reject) => {
        timer = window.setTimeout(() => reject(new Error('AudioContext.resume() timed out')), RESUME_TIMEOUT_MS);
      }),
    ]);
    if (String(context.state) !== 'running') throw new Error(`AudioContext.resume() left state ${context.state}`);
  } finally {
    window.clearTimeout(timer);
  }
}

async function wake(current: AudioGraph, reason: string) {
  const { context, element, binding } = current;
  if (!element || !active(element) || context.state === 'running' || current.waking) return;
  const epoch = binding?.playbackEpoch;
  const isCurrent = () => graph === current && current.element === element && current.binding === binding
    && binding?.playbackEpoch === epoch;
  const canRollback = () => binding && isCurrent() && flowing(element, binding);
  current.waking = true;
  try {
    if (reason === 'watchdog' && binding) {
      binding.bypass = true;
      updateRoute(current);
    }
    await resumeContext(context);
    if (reason === 'watchdog' && isCurrent()) {
      console.debug(RECOVERY_TAG, 'Direct route restored', { reason, state: context.state, position: element.currentTime });
    }
  } catch (error) {
    if (!isCurrent()) return;
    if (!current.resumeLogged) {
      current.resumeLogged = true;
      console.warn(RECOVERY_TAG, 'Resume failed', { reason, state: context.state, position: element.currentTime, error });
    }
    if (!binding || !canRollback()) return;
    try {
      // A: a true source → destination route, independent of any optional processor.
      if (reason === 'watchdog') throw error; // Already tried resume on this route.
      binding.bypass = true;
      updateRoute(current);
      await resumeContext(context);
      if (isCurrent()) console.debug(RECOVERY_TAG, 'Direct route restored', { reason, state: context.state, position: element.currentTime });
    } catch (fallbackError) {
      if (canRollback()) retireGraph(current, element, reason, fallbackError);
    }
  } finally {
    current.waking = false;
    if (isCurrent() && String(context.state) === 'running') {
      current.resumeLogged = false;
      // Keep a successful bypass for this stream. A new stream can try processing again.
      if (!binding) attachAudioGraph(element, current.fallback);
    }
  }
}

function retireGraph(current: AudioGraph, element: HTMLAudioElement, reason: string, error: unknown) {
  const { context } = current;
  console.warn(RECOVERY_TAG, 'Switching to native output', { reason, state: context.state, position: element.currentTime, error });
  // B: disconnecting the old source cannot restore native output. Do not bind its replacement.
  graphUnavailable = true;
  releaseAudioGraph(element);
  graph = null;
  if (context.state !== 'closed') void context.close().catch(() => undefined);
  current.fallback(element);
}

function resetWatchdogSample(b: Binding) {
  b.position = b.sampledAt = undefined;
  b.advancingMs = 0;
}

function stopWatchdog(b: Binding) {
  window.clearInterval(b.timer);
  b.timer = undefined;
  resetWatchdogSample(b);
}

/** Invalidate an in-flight recovery before changing the source (even when its URL is reused). */
export function audioGraphStreamChanging(element: HTMLAudioElement) {
  const current = graph;
  const b = current?.element === element ? current.binding : null;
  if (!current || !b) return;
  b.playbackEpoch++;
  b.waiting = true;
  stopWatchdog(b);
  if (b.bypass && current.context.state === 'running') {
    b.bypass = false;
    updateRoute(current);
  }
}

function watchPlayback(current: AudioGraph, a: HTMLAudioElement, b: Binding) {
  const { signal } = b.events;
  const start = () => {
    if (!flowing(a, b) || b.timer !== undefined) return;
    b.position = a.currentTime;
    b.sampledAt = performance.now();
    b.timer = window.setInterval(() => {
      if (!flowing(a, b)) {
        resetWatchdogSample(b);
        if (!active(a)) stopWatchdog(b);
        return;
      }
      const position = a.currentTime;
      const now = performance.now();
      const advanced = b.position !== undefined && position > b.position;
      const elapsed = now - (b.sampledAt ?? now);
      b.position = position;
      b.sampledAt = now;
      if (!advanced || current.context.state === 'running') {
        b.advancingMs = 0;
        return;
      }
      // Do not count time when this callback could not observe playback (e.g. a frozen tab).
      b.advancingMs += Math.min(elapsed, WATCHDOG_MS);
      if (b.advancingMs >= SILENCE_MS && !current.waking) {
        if (!b.watchdogLogged) {
          b.watchdogLogged = true;
          console.warn(RECOVERY_TAG, 'Watchdog: media advances while context is not running', {
            state: current.context.state, position, advancingMs: b.advancingMs, readyState: a.readyState,
          });
        }
        b.advancingMs = 0;
        void wake(current, 'watchdog');
      }
    }, WATCHDOG_MS);
  };
  a.addEventListener('playing', () => {
    b.waiting = false;
    start();
  }, { signal });
  a.addEventListener('waiting', () => { b.waiting = true; stopWatchdog(b); }, { signal });
  a.addEventListener('seeking', () => resetWatchdogSample(b), { signal });
  a.addEventListener('seeked', start, { signal });
  for (const event of ['pause', 'ended', 'emptied', 'error']) {
    a.addEventListener(event, () => {
      if (event === 'pause' && active(a)) return; // queued before a newer play()
      stopWatchdog(b);
    }, { signal });
  }
  start();
}

/** Page lifecycle must not create a new context or wake a paused player. */
export function wakeAudioGraph(reason: 'visibilitychange' | 'pageshow') {
  if (graph) void wake(graph, reason);
}

/** Call from the player's play path to unlock Web Audio in the user's gesture. The element still plays directly. */
export function prepareAudioGraph(element: HTMLAudioElement, fallback: NativeFallback) {
  if (!STANDALONE || graphUnavailable || typeof AudioContext === 'undefined' || !isSameOriginAudioUrl(element.src)) return;
  if (!graph) {
    if (navigator.userActivation?.hasBeenActive === false) return;
    let context: AudioContext | undefined;
    try {
      context = new AudioContext();
      const c = context;
      const filters = EQ_FREQUENCIES.map((freq, i) => {
        const filter = c.createBiquadFilter();
        filter.type = i === 0 ? 'lowshelf' : i === EQ_FREQUENCIES.length - 1 ? 'highshelf' : 'peaking';
        filter.frequency.value = freq;
        if (filter.type === 'peaking') filter.Q.value = 0.85;
        return filter;
      });
      updateGains(filters);
      for (let i = 1; i < filters.length; i++) filters[i - 1].connect(filters[i]);
      const output = c.createGain();
      filters[filters.length - 1].connect(output);
      output.connect(c.destination);
      const current: AudioGraph = { context: c, filters, output, element, binding: null, fallback, waking: false, resumeLogged: false };
      graph = current;
      c.addEventListener('statechange', () => {
        if (graph !== current) return;
        const a = current.element;
        const state = String(c.state); // Safari also reports "interrupted".
        if (state === 'running') {
          current.resumeLogged = false;
          if (current.binding) {
            current.binding.watchdogLogged = false;
            resetWatchdogSample(current.binding);
          }
          if (a && !current.binding) attachAudioGraph(a, current.fallback);
        } else if (current.binding && (state === 'suspended' || state === 'interrupted' || state === 'closed')) {
          void wake(current, 'statechange');
        }
      });
    } catch (error) {
      if (context) void context.close().catch(() => undefined);
      graphUnavailable = true;
      console.warn('Equalizer audio graph is unavailable', error);
      return;
    }
  }
  if (graph.binding && graph.element !== element) return;
  graph.element = element;
  void wake(graph, 'play');
}

/** Taking over audio output is irreversible for this element, so only do it for a playing local source. */
export function attachAudioGraph(element: HTMLAudioElement, fallback: NativeFallback) {
  if (!active(element) || !isSameOriginAudioUrl(element.src)) return;
  prepareAudioGraph(element, fallback);
  if (!graph || graph.context.state !== 'running' || graph.binding || attemptedSources.has(element)
    || element.readyState < HTMLMediaElement.HAVE_FUTURE_DATA || !isSameOriginAudioUrl(element.currentSrc)) return;
  attemptedSources.add(element);
  try {
    const source = graph.context.createMediaElementSource(element);
    const binding: Binding = {
      source, events: new AbortController(), bypass: false, waiting: false,
      advancingMs: 0, playbackEpoch: 0, watchdogLogged: false,
    };
    graph.binding = binding;
    updateRoute(graph);
    watchPlayback(graph, element, binding);
  } catch (error) {
    console.warn(RECOVERY_TAG, 'Could not attach audio input', error);
    if (graph.binding) {
      try {
        graph.binding.bypass = true;
        updateRoute(graph);
        watchPlayback(graph, element, graph.binding);
      } catch (routeError) {
        retireGraph(graph, element, 'attach', routeError);
      }
    }
  }
}

export const usesAudioGraph = (element: HTMLAudioElement) => graph?.element === element && !!graph.binding;

/** Release only a retired element; disconnect() does not restore native output. */
export function releaseAudioGraph(element: HTMLAudioElement) {
  if (graph?.element !== element) return;
  const { binding } = graph;
  if (binding) {
    stopWatchdog(binding);
    binding.events.abort();
    binding.source.disconnect();
  }
  graph.binding = null;
  graph.element = null;
}

/** Wave taps this node; it must never change the route from the source to the speakers. */
export function playingAudioGraph(element?: HTMLAudioElement): { context: AudioContext; tap: AudioNode } | null {
  if (!graph?.binding || !graph.element || (element && graph.element !== element) || !active(graph.element)
    || graph.context.state !== 'running') return null;
  return { context: graph.context, tap: graph.binding.bypass ? graph.binding.source : graph.output };
}
