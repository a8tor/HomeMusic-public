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
  if (graph) updateGains(graph.filters);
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
type AudioGraph = {
  context: AudioContext;
  filters: BiquadFilterNode[];
  output: BiquadFilterNode;
  element: HTMLAudioElement | null;
  source: MediaElementAudioSourceNode | null;
};
let graph: AudioGraph | null = null;
let graphUnavailable = false;
const attemptedSources = new WeakSet<HTMLAudioElement>();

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

function wake(context: AudioContext) {
  if (context.state !== 'running' && context.state !== 'closed') void context.resume().catch(() => undefined);
}

/** Call from the player's play path to unlock Web Audio in the user's gesture. The element still plays directly. */
export function prepareAudioGraph(element: HTMLAudioElement) {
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
      const output = filters[filters.length - 1];
      output.connect(c.destination);
      graph = { context: c, filters, output, element, source: null };
      c.addEventListener('statechange', () => {
        const a = graph?.element;
        if (!a || a.paused || a.ended) return;
        if (c.state === 'running' && a.readyState >= HTMLMediaElement.HAVE_CURRENT_DATA) attachAudioGraph(a);
        else if (graph?.source) wake(c);
      });
    } catch (error) {
      if (context) void context.close().catch(() => undefined);
      graphUnavailable = true;
      console.warn('Equalizer audio graph is unavailable', error);
      return;
    }
  }
  if (graph.source && graph.element !== element) return;
  graph.element = element;
  wake(graph.context);
}

/** Taking over audio output is irreversible for this element, so only do it for a playing local source. */
export function attachAudioGraph(element: HTMLAudioElement) {
  if (element.paused || element.ended || !isSameOriginAudioUrl(element.src)) return;
  prepareAudioGraph(element);
  if (!graph || graph.context.state !== 'running' || graph.source || attemptedSources.has(element)
    || element.readyState < HTMLMediaElement.HAVE_CURRENT_DATA || !isSameOriginAudioUrl(element.currentSrc)) return;
  attemptedSources.add(element);
  try {
    const source = graph.context.createMediaElementSource(element);
    graph.source = source;
    source.connect(graph.filters[0]);
  } catch (error) {
    // If the element was already taken over before a connection error, give it an output path.
    graph.source?.connect(graph.context.destination);
    console.warn('Equalizer audio input is unavailable', error);
  }
}

export const usesAudioGraph = (element: HTMLAudioElement) => graph?.element === element && !!graph.source;

/** Release a retired media element. The context and filters will be reused by the next local source. */
export function releaseAudioGraph(element: HTMLAudioElement) {
  if (graph?.element !== element) return;
  graph.source?.disconnect();
  graph.source = null;
  graph.element = null;
}

/** Wave may insert an analyser after the filters while this element is playing. */
export function playingAudioGraph(element?: HTMLAudioElement): Pick<AudioGraph, 'context' | 'output'> | null {
  if (!graph?.source || !graph.element || (element && graph.element !== element) || graph.element.paused
    || graph.element.ended || graph.context.state !== 'running') return null;
  return graph;
}
