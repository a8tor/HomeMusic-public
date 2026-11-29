import { useCallback, useState } from 'react';
import { useAsync } from '../lib/hooks';
import { createPortal } from 'react-dom';
import { api } from '../api/client';
import { setDisliked, useDisliked, type DislikeTarget } from '../lib/dislikes';
import { STANDALONE } from '../lib/embedded';
import { attachAudioGraph } from '../lib/equalizer';
import { addToQueue, listenAudio, next, playNext, stopListening, useListen, type ListenTrack } from '../lib/listen';
import { canPlayAll } from '../lib/player';
import { enc, navigate } from '../lib/router';
import { useSession } from '../lib/session';
import { attempt, confirmDialog } from '../lib/ui';
import { artistSeed, canWave, startWave, trackSeed } from '../lib/wave';
import { Equalizer } from './Equalizer';
import { Icon, type IconName } from './Icon';
import { PlaylistPicker, type PlaylistPick } from './pickers';
import { IconButton, Sheet, cx } from './ui';

export interface MenuTrack {
  title: string;
  artist: string;
  ref?: string | null;
  nd_song_id?: string | null;
  artist_ref?: string | null;
  album_ref?: string | null;
  /** the song's Navidrome album and artist (the library pages of a browser) */
  nd_album_id?: string | null;
  nd_artist_id?: string | null;
  /** the track for the page player's queue («Играть следующим», «В очередь»); none — not offered */
  listen?: ListenTrack;
  /** the track is one of our library files (a Hub id, not just a Navidrome one): «Удалить из библиотеки» */
  inLibrary?: boolean;
  library_track_id?: number | null;
}

/** An action a screen adds to the menu (a playlist's «Убрать из плейлиста»). */
export interface MenuExtra {
  icon: IconName;
  label: string;
  hint?: string;
  onClick: () => void;
}

/** ⋯ of a track row (catalog or library): «Играть следующим» / «В очередь» where the page's own player plays (a
 * browser; inside the app its player has them), «В плейлист», «К альбому» / «К исполнителю», «Волна по треку» /
 * «по исполнителю» (MIXES.md 7) where the wave can play, and «Не нравится» for the track and for its artist
 * (MIXES.md 3.2) — it keeps them out of mixes and «Моя волна»; set again, it is taken off. A track disliked while
 * the page's player plays it is skipped. */
export function TrackMenuButton({ track, extra, className, inPlayer }: { track: MenuTrack; extra?: MenuExtra[]; className?: string; inPlayer?: boolean }) {
  const [panel, setPanel] = useState<'menu' | 'equalizer' | null>(null);
  const close = useCallback(() => setPanel(null), []);
  const openEqualizer = () => {
    const audio = listenAudio();
    if (audio) attachAudioGraph(audio);
    setPanel('equalizer');
  };
  return (
    <>
      <IconButton icon="more" label={`Ещё: «${track.title}»`} onClick={() => setPanel('menu')} className={cx('text-muted hover:text-fg', className)} />
      {panel === 'menu' && createPortal(<TrackMenu track={track} extra={extra} inPlayer={inPlayer} onClose={close}
        onEqualizer={inPlayer && STANDALONE ? openEqualizer : undefined} />, document.body)}
      {panel === 'equalizer' && createPortal(<Equalizer onClose={close} />, document.body)}
    </>
  );
}

/** Library songs go into the playlist at once; a catalog track is downloaded into it (it appears once imported). */
async function addToPlaylist(track: MenuTrack, pick: PlaylistPick): Promise<boolean> {
  const name = pick.kind === 'existing' ? pick.playlist.name : pick.name;
  if (track.nd_song_id) {
    const r = await attempt(async () => {
      const id = pick.kind === 'existing' ? pick.playlist.id : (await api.createPlaylist(pick.name)).id;
      return api.addToPlaylist(id, { song_ids: [track.nd_song_id as string] });
    }, `Добавлено в «${name}»`);
    return !!r;
  }
  if (!track.ref) return false;
  const r = await attempt(
    () =>
      api.download({
        track_refs: [track.ref as string],
        playlist_id: pick.kind === 'existing' ? pick.playlist.id : null,
        new_playlist_name: pick.kind === 'new' ? pick.name : null,
      }),
    `Скачиваем — трек появится в «${name}»`,
  );
  return !!r;
}

/** `inPlayer`: opened from a player (the mini player, `/player` and its queue): a wave started here is the player's. */
function TrackMenu({ track, extra, inPlayer, onClose, onEqualizer }: {
  track: MenuTrack; extra?: MenuExtra[]; inPlayer?: boolean; onClose: () => void; onEqualizer?: () => void;
}) {
  const { me } = useSession();
  const trashPolicy = useAsync((signal) => api.libraryPolicy(signal), []);
  const trashDays = trashPolicy.data?.trash_days ?? 30;
  const [picking, setPicking] = useState(false);
  const [busy, setBusy] = useState(false);
  const trackWave = trackSeed(track);
  const artistWave = artistSeed(track);
  const target: DislikeTarget = { ref: track.ref, nd_song_id: track.nd_song_id, artist: track.artist, title: track.title };
  const artist: DislikeTarget | null = track.artist_ref ? { artist_ref: track.artist_ref, artist: track.artist } : null;
  const disliked = useDisliked(target);
  const artistDisliked = useDisliked(artist ?? { artist_ref: '\u0000' });
  const playing = useListen((s) => !!track.ref && s.track?.ref === track.ref);
  const hasQueue = useListen((s) => !!s.track);
  // the page's own player plays here (a browser, an app without `playQueue`)
  const queueable = !!track.listen && !canPlayAll() && !playing;
  const albumTo = track.album_ref ? `/album/${enc(track.album_ref)}` : STANDALONE && track.nd_album_id ? `/lib/album/${enc(track.nd_album_id)}` : null;
  const artistTo = track.artist_ref ? `/artist/${enc(track.artist_ref)}` : STANDALONE && track.nd_artist_id ? `/lib/artist/${enc(track.nd_artist_id)}` : null;
  const go = (to: string) => {
    onClose();
    navigate(to);
  };

  const toggle = (t: DislikeTarget, on: boolean) => {
    onClose();
    void setDisliked(t, !on).then((ok) => {
      if (ok && !on && playing && !next()) stopListening();
    });
  };

  // Deleting a library file is an admin-only action: the menu never learns who added the track
  // (TrackOut/LibTrackOut don't carry `added_by`), so a regular user is not offered it here.
  const libraryId = track.inLibrary ? track.library_track_id : null;
  const canDelete = !!me.is_admin && libraryId != null;
  const removeFromLibrary = async () => {
    if (libraryId == null) return;
    const ok = await confirmDialog({
      title: 'Удалить из библиотеки?',
      body: `«${track.title}» — ${track.artist}\nФайл переместится в корзину и будет удалён через ${trashDays} дней.`,
      okLabel: 'Удалить',
      danger: true,
    });
    if (!ok) return;
    const r = await attempt(() => api.deleteTrack(libraryId), 'Удалено из библиотеки');
    if (r) onClose();
  };

  if (picking)
    return (
      <PlaylistPicker
        open
        busy={busy}
        onClose={onClose}
        onPick={async (pick) => {
          setBusy(true);
          const ok = await addToPlaylist(track, pick);
          setBusy(false);
          if (ok) onClose();
        }}
      />
    );

  return (
    <Sheet open onClose={onClose} title={`${track.artist} — ${track.title}`}>
      <div className="-mx-4 -my-3 flex flex-col py-1">
        {onEqualizer && <MenuItem icon="volume" label="Эквалайзер" onClick={onEqualizer} />}
        {queueable && (
          <>
            <MenuItem
              icon="queue"
              label="Играть следующим"
              onClick={() => {
                onClose();
                playNext([track.listen as ListenTrack]);
              }}
            />
            <MenuItem
              icon="plus"
              label="Добавить в очередь"
              hint={hasQueue ? undefined : 'Сейчас ничего не играет — начнёт играть'}
              onClick={() => {
                onClose();
                addToQueue([track.listen as ListenTrack]);
              }}
            />
          </>
        )}
        {(track.nd_song_id || track.ref) && (
          <MenuItem
            icon="playlist"
            label="Добавить в плейлист"
            hint={track.nd_song_id ? undefined : 'Трек скачается в библиотеку'}
            onClick={() => setPicking(true)}
          />
        )}
        {extra?.map((x) => (
          <MenuItem
            key={x.label}
            icon={x.icon}
            label={x.label}
            hint={x.hint}
            onClick={() => {
              onClose();
              x.onClick();
            }}
          />
        ))}
        {albumTo && <MenuItem icon="disc" label="Перейти к альбому" onClick={() => go(albumTo)} />}
        {artistTo && <MenuItem icon="user" label="Перейти к исполнителю" hint={track.artist} onClick={() => go(artistTo)} />}
        {canWave() && trackWave && (
          <MenuItem
            icon="wave"
            label="Волна по треку"
            hint="Бесконечный поток похожего, начиная с этого трека"
            onClick={() => {
              onClose();
              void startWave(trackWave, inPlayer ? 'player' : trackWave.ref?.startsWith('file:') ? 'search_file' : 'track_menu');
            }}
          />
        )}
        {canWave() && artistWave && (
          <MenuItem
            icon="wave"
            label="Волна по исполнителю"
            hint={track.artist}
            onClick={() => {
              onClose();
              void startWave(artistWave, inPlayer ? 'player' : 'artist_menu');
            }}
          />
        )}
        <MenuItem
          icon="ban"
          active={disliked}
          label={disliked ? 'Убрать «Не нравится»' : 'Не нравится'}
          hint={disliked ? 'Трек снова может попадать в миксы' : 'Трек не будет попадать в миксы и «Мою волну»'}
          onClick={() => toggle(target, disliked)}
        />
        {artist && (
          <MenuItem
            icon="user"
            active={artistDisliked}
            label={artistDisliked ? `Убрать «Не нравится» с исполнителя` : 'Не нравится исполнитель'}
            hint={track.artist}
            onClick={() => toggle(artist, artistDisliked)}
          />
        )}
        {canDelete && (
          <MenuItem
            icon="trash"
            label="Удалить из библиотеки"
            hint={`Файл уйдёт в корзину на ${trashDays} дней`}
            onClick={() => void removeFromLibrary()}
          />
        )}
      </div>
    </Sheet>
  );
}

function MenuItem({ icon, label, hint, active, onClick }: { icon: IconName; label: string; hint?: string; active?: boolean; onClick: () => void }) {
  return (
    <button type="button" onClick={onClick} className="flex min-h-14 items-center gap-4 px-4 py-2 text-left transition hover:bg-fg/5 active:bg-fg/10">
      <Icon name={icon} size={22} className={cx('shrink-0', active ? 'text-accent' : 'text-muted')} />
      <span className="min-w-0 flex-1">
        <span className="block text-[15px]">{label}</span>
        {hint && <span className="block text-[13px] text-muted">{hint}</span>}
      </span>
    </button>
  );
}
