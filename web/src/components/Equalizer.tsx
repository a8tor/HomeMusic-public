import { useEffect, useState, useSyncExternalStore, type FormEvent } from 'react';
import { ApiError, errorMessage } from '../api/client';
import { equalizerApi } from '../api/equalizer';
import type { EqPreset } from '../api/types';
import {
  EQ_MAX_GAIN, EQ_MIN_GAIN, applyPreset, getCurrentBands, getEqSettings, refreshEqSettings,
  removeEqPreset, resetBands, setBandGain, setEnabled, subscribeEqSettings,
} from '../lib/equalizer';
import { useAsync } from '../lib/hooks';
import { useSession } from '../lib/session';
import { Button, Field, IconButton, Sheet, cx } from './ui';

const gainLabel = new Intl.NumberFormat('ru', { maximumFractionDigits: 2, signDisplay: 'exceptZero' });

export function Equalizer({ onClose }: { onClose: () => void }) {
  const { me } = useSession();
  const settings = useSyncExternalStore(subscribeEqSettings, getEqSettings);
  const presets = useAsync(equalizerApi.listPresets, [me.id]);
  const [naming, setNaming] = useState(false);
  const [name, setName] = useState('');
  const [saving, setSaving] = useState(false);
  const [deleting, setDeleting] = useState<number | null>(null);
  const [error, setError] = useState<string>();
  const busy = saving || deleting !== null;

  useEffect(() => { void refreshEqSettings(); }, [me.id]);
  useEffect(() => {
    if (presets.error) console.warn('Could not load equalizer presets', presets.error);
  }, [presets.error]);

  const reportPresetError = (error: unknown) => {
    if (error instanceof ApiError && error.status === 0) console.warn('Could not sync equalizer presets', error);
    else setError(errorMessage(error));
  };

  const save = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (busy || !name.trim()) return;
    setSaving(true);
    setError(undefined);
    try {
      const preset = await equalizerApi.createPreset({ name: name.trim(), bands: getCurrentBands() });
      presets.setData((items) => [...(items ?? []), preset].sort((a, b) => a.name.localeCompare(b.name)));
      setName('');
      setNaming(false);
    } catch (error) {
      reportPresetError(error);
    } finally {
      setSaving(false);
    }
  };

  const remove = async (preset: EqPreset) => {
    setDeleting(preset.id);
    setError(undefined);
    try {
      await removeEqPreset(preset.id);
      presets.setData((items) => items?.filter((item) => item.id !== preset.id));
    } catch (error) {
      reportPresetError(error);
    } finally {
      setDeleting(null);
    }
  };

  return (
    <Sheet open onClose={onClose} title="Эквалайзер">
      <div className="flex flex-wrap items-center gap-2">
        <button
          type="button"
          role="switch"
          aria-checked={settings.enabled}
          aria-label="Включить эквалайзер"
          onClick={() => setEnabled(!settings.enabled)}
          className="flex min-h-11 flex-auto items-center justify-between gap-3 rounded-lg bg-raised px-3 text-sm hover:bg-hover"
        >
          {settings.enabled ? 'Включён' : 'Выключен'}
          <span aria-hidden="true" className={cx('relative h-6 w-10 rounded-full transition-colors', settings.enabled ? 'bg-accent' : 'bg-line')}>
            <span className={cx('absolute top-0.5 h-5 w-5 rounded-full bg-white shadow transition-all', settings.enabled ? 'left-[18px]' : 'left-0.5')} />
          </span>
        </button>
        <Button small disabled={!settings.enabled} onClick={resetBands}>Сбросить</Button>
        {!naming && (
          <Button small icon="plus" disabled={busy} onClick={() => { setNaming(true); setError(undefined); }}>Сохранить пресет</Button>
        )}
      </div>

      <fieldset className="mt-4 min-w-0">
        <legend className="text-sm font-semibold">Усиление, дБ</legend>
        <div className="overflow-x-auto py-1">
          <div className="grid min-w-[21rem] grid-cols-10 gap-y-2">
            {settings.bands.map(({ freq_hz, gain_db }) => {
              const khz = freq_hz >= 1000;
              const freq = khz ? freq_hz / 1000 : freq_hz;
              const unit = khz ? 'кГц' : 'Гц';
              const gain = gainLabel.format(gain_db);
              return (
                <label key={freq_hz} className="flex min-w-0 flex-col items-center gap-1.5 text-xs tabular-nums">
                  <span aria-hidden="true" className="text-fg">{gain}</span>
                  <input
                    type="range"
                    min={EQ_MIN_GAIN}
                    max={EQ_MAX_GAIN}
                    step="any"
                    value={gain_db}
                    aria-label={`${freq} ${unit}`}
                    aria-valuetext={`${gain} дБ`}
                    className="h-28 w-7 cursor-pointer touch-pan-x accent-accent [direction:rtl] [writing-mode:vertical-lr] sm:h-36"
                    onChange={(e) => setBandGain(freq_hz, Math.round(e.currentTarget.valueAsNumber * 10) / 10)}
                  />
                  <span aria-hidden="true" className="text-center leading-tight text-muted">{freq}<br />{unit}</span>
                </label>
              );
            })}
          </div>
        </div>
      </fieldset>

      <section className="mt-4 space-y-2 border-t border-line pt-2" aria-label="Пресеты">
        <div className="flex items-center justify-between gap-2">
          <h3 className="text-sm font-semibold">Пресеты</h3>
          <IconButton icon="refresh" label="Обновить настройки и пресеты" size={17} busy={presets.loading} disabled={busy}
            onClick={() => { presets.reload(); void refreshEqSettings(); }} />
        </div>
        {presets.data?.length === 0 && <p className="text-sm text-muted">Нет сохранённых пресетов</p>}
        {!!presets.data?.length && (
          <ul className="space-y-1">
            {presets.data.map((preset) => {
              const active = settings.active_preset_id === preset.id
                && settings.bands.every((band, i) => band.gain_db === preset.bands[i]?.gain_db);
              return (
                <li key={preset.id} className="flex items-center gap-1">
                  <button type="button" aria-pressed={active} disabled={deleting === preset.id} onClick={() => applyPreset(preset)}
                    className={cx('min-h-11 min-w-0 flex-1 truncate rounded-lg border px-3 text-left text-sm transition disabled:opacity-50',
                      active ? 'border-accent bg-accent/15 text-accent' : 'border-line bg-raised text-fg hover:bg-hover')}>
                    {preset.name}
                  </button>
                  <IconButton icon="trash" label={`Удалить пресет «${preset.name}»`} size={18} disabled={busy || presets.loading}
                    busy={deleting === preset.id} onClick={() => void remove(preset)} />
                </li>
              );
            })}
          </ul>
        )}
        {naming && (
          <form className="space-y-2" onSubmit={(event) => void save(event)}>
            <Field label="Название пресета">
              <input className="input" value={name} required maxLength={128} autoFocus
                onChange={(e) => setName(e.currentTarget.value)} />
            </Field>
            <div className="flex justify-end gap-2">
              <Button small variant="ghost" disabled={saving} onClick={() => { setNaming(false); setError(undefined); }}>Отмена</Button>
              <Button small type="submit" variant="primary" busy={saving} disabled={busy || presets.loading || !name.trim()}>Сохранить</Button>
            </div>
          </form>
        )}
        {error && <p role="alert" className="text-sm text-danger">{error}</p>}
      </section>
    </Sheet>
  );
}
