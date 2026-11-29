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
  output: AudioNode;
  analyser: AnalyserNode;
  buf: Float32Array<ArrayBuffer>;
} | null = null;
let unavailable = false;

/** The player handles source binding and resuming on play, playing and statechange. */
export function attachLoudness(a: HTMLAudioElement) {
  if (loudness || unavailable || !loudnessEnabled() || !isSameOriginAudioUrl(a.currentSrc || a.src)) return;
  const graph = playingAudioGraph(a);
  if (!graph) return;
  const { context, output } = graph;
  let analyser: AnalyserNode | undefined;
  try {
    analyser = context.createAnalyser();
    analyser.fftSize = 1024;
    analyser.smoothingTimeConstant = 0;
    const buf = new Float32Array(analyser.fftSize);
    analyser.connect(context.destination);
    output.connect(analyser);
    output.disconnect(context.destination);
    loudness = { context, output, analyser, buf };
  } catch (error) {
    // Leave the direct route from the filters intact if the optional analyser fails.
    analyser?.disconnect();
    unavailable = true;
    console.warn('Wave loudness is unavailable', error);
  }
}

/** Instantaneous RMS of what plays, 0..1 (0 when not connected). The caller smooths it. */
export function readRms(): number {
  if (!loudness) return 0;
  const { context, output, analyser, buf } = loudness;
  if (!loudnessEnabled()) {
    output.connect(context.destination);
    output.disconnect(analyser);
    analyser.disconnect();
    loudness = null;
    return 0;
  }
  if (!playingAudioGraph()) return 0;
  analyser.getFloatTimeDomainData(buf);
  let sum = 0;
  for (let i = 0; i < buf.length; i++) sum += buf[i] * buf[i];
  return Math.min(1, Math.sqrt(sum / buf.length) * 3.2);
}
