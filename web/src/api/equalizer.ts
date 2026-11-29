import { request } from './client';
import type { EqPreset, EqSettings } from './types';

const ROOT = '/api/equalizer';
type PresetFields = Pick<EqPreset, 'name' | 'bands'>;

export const equalizerApi = {
  listPresets: (signal?: AbortSignal) => request<EqPreset[]>('GET', `${ROOT}/presets`, { signal }),
  createPreset: (json: PresetFields, signal?: AbortSignal) => request<EqPreset>('POST', `${ROOT}/presets`, { json, signal }),
  updatePreset: (id: number, json: Partial<PresetFields>, signal?: AbortSignal) =>
    request<EqPreset>('PUT', `${ROOT}/presets/${id}`, { json, signal }),
  deletePreset: (id: number, signal?: AbortSignal) => request<void>('DELETE', `${ROOT}/presets/${id}`, { signal }),
  getSettings: (signal?: AbortSignal) => request<EqSettings>('GET', `${ROOT}/settings`, { signal }),
  updateSettings: (json: Partial<EqSettings>, signal?: AbortSignal) => request<EqSettings>('PUT', `${ROOT}/settings`, { json, signal }),
};
