import { isDesktop } from './desktop';
import { isSameOriginAudioUrl, playingAudioGraph } from './equalizer';

/** Loudness for the desktop «Моя волна» glow, measured after EQ in the page player's graph. */

const FLAG = 'hm-wave-audio';

export function loudnessEnabled(): boolean {
  if (!isDesktop() || typeof AudioContext === 'undefined') return false;
  try {
    if (localStorage.getItem(FLAG) === '0') return false;
  } catch { /* storage unavailable: the default below */ }
  return true;
}

let loudness: {
  context: AudioContext;
  tap: AudioNode;
  analyser: AnalyserNode;
  buf: Float32Array<ArrayBuffer>;
} | null = null;
let failedContext: AudioContext | null = null;

function detachLoudness() {
  if (!loudness) return;
  const { tap, analyser } = loudness;
  loudness = null;
  try { tap.disconnect(analyser); } catch { /* the player already released this source */ }
}

/** The player handles source binding and resuming on play, playing and statechange. */
export function attachLoudness(a: HTMLAudioElement) {
  if (!loudnessEnabled() || !isSameOriginAudioUrl(a.currentSrc || a.src)) return;
  const graph = playingAudioGraph(a);
  if (!graph || graph.context === failedContext) return;
  const { context, tap } = graph;
  if (loudness?.tap === tap) return;
  detachLoudness();
  let analyser: AnalyserNode | undefined;
  try {
    analyser = context.createAnalyser();
    analyser.fftSize = 1024;
    analyser.smoothingTimeConstant = 0;
    const buf = new Float32Array(analyser.fftSize);
    // An AnalyserNode works with its output unconnected; it is never in the speaker route.
    tap.connect(analyser);
    loudness = { context, tap, analyser, buf };
  } catch (error) {
    failedContext = context;
    console.warn('[hm-audio-recovery] Wave analyser unavailable', { state: context.state, error });
  }
}

/** Instantaneous RMS of what plays, 0..1 (0 when not connected). The caller smooths it. */
export function readRms(): number {
  if (!loudness) return 0;
  const { context, tap, analyser, buf } = loudness;
  if (!loudnessEnabled() || context.state === 'closed') {
    detachLoudness();
    return 0;
  }
  if (playingAudioGraph()?.tap !== tap) return 0;
  analyser.getFloatTimeDomainData(buf);
  let sum = 0;
  for (let i = 0; i < buf.length; i++) sum += buf[i] * buf[i];
  return Math.min(1, Math.sqrt(sum / buf.length) * 3.2);
}
