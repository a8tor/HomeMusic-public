"""SQLite (WAL) engine, async sessions and Alembic migrations on startup."""

from __future__ import annotations

import asyncio
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from pathlib import Path
from sqlite3 import SQLITE_BUSY

from sqlalchemy import event
from sqlalchemy.exc import OperationalError
from sqlalchemy.ext.asyncio import AsyncEngine, AsyncSession, async_sessionmaker, create_async_engine
from sqlalchemy.pool import StaticPool

from app.config import get_settings

_engine: AsyncEngine | None = None
_sessionmaker: async_sessionmaker[AsyncSession] | None = None


def sqlite_busy(exc: OperationalError) -> bool:
    """Match SQLite BUSY (including extended codes such as BUSY_SNAPSHOT), not other DB errors."""
    return (getattr(exc.orig, "sqlite_errorcode", 0) & 0xff) == SQLITE_BUSY


def _set_pragmas(dbapi_conn, _record) -> None:
    """Configure SQLite for concurrent access with WAL mode and aggressive retry."""
    cur = dbapi_conn.cursor()
    cur.execute("PRAGMA journal_mode=WAL")
    cur.execute("PRAGMA synchronous=NORMAL")
    cur.execute("PRAGMA foreign_keys=ON")
    # Увеличен busy_timeout с 10s до 60s для high-concurrency сценариев
    cur.execute("PRAGMA busy_timeout=60000")
    # Дополнительные pragmas для оптимизации concurrent access
    cur.execute("PRAGMA wal_autocheckpoint=1000")
    cur.execute("PRAGMA temp_store=MEMORY")
    cur.close()


def init_engine(db_path: Path | None = None) -> AsyncEngine:
    global _engine, _sessionmaker
    path = db_path or get_settings().db_path
    path.parent.mkdir(parents=True, exist_ok=True)
    # StaticPool: избегаем conn pool overhead для SQLite (используем одно conn в потоке)
    _engine = create_async_engine(
        f"sqlite+aiosqlite:///{path.as_posix()}",
        connect_args={"timeout": 30},
        # Используем StaticPool для более предсказуемого поведения с SQLite
        poolclass=StaticPool,
    )
    event.listen(_engine.sync_engine, "connect", _set_pragmas)
    _sessionmaker = async_sessionmaker(_engine, expire_on_commit=False)
    return _engine


def engine() -> AsyncEngine:
    if _engine is None:
        init_engine()
    assert _engine is not None
    return _engine


def sessionmaker() -> async_sessionmaker[AsyncSession]:
    if _sessionmaker is None:
        init_engine()
    assert _sessionmaker is not None
    return _sessionmaker


@asynccontextmanager
async def session_scope() -> AsyncIterator[AsyncSession]:
    """Session that commits on success and rolls back on error.
    
    Retries on SQLITE_BUSY with exponential backoff (up to 5 attempts, max 6.4s).
    """
    max_retries = 5
    
    for attempt in range(max_retries + 1):
        try:
            async with sessionmaker()() as s:
                try:
                    yield s
                    await s.commit()
                    return
                except BaseException:
                    await s.rollback()
                    raise
        except OperationalError as e:
            if sqlite_busy(e) and attempt < max_retries:
                # Exponential backoff: 100ms, 200ms, 400ms, 800ms, 1600ms, 3200ms
                wait_time = (100 * (2 ** attempt)) / 1000
                await asyncio.sleep(wait_time)
                continue
            raise


async def get_session() -> AsyncIterator[AsyncSession]:
    """FastAPI dependency. Use with `scope="function"`: the commit then happens before the response is sent
    (with the default request scope a client could see a stale state right after a write, e.g. 401 after login),
    and long responses (SSE) don't hold a connection."""
    async with session_scope() as s:
        yield s


def run_migrations(db_path: Path | None = None) -> None:
    """alembic upgrade head (sync, called once at startup before the event loop work starts)."""
    from alembic import command
    from alembic.config import Config

    path = db_path or get_settings().db_path
    path.parent.mkdir(parents=True, exist_ok=True)
    root = Path(__file__).resolve().parent.parent
    cfg = Config(str(root / "alembic.ini"))
    cfg.set_main_option("script_location", str(root / "migrations"))
    cfg.set_main_option("sqlalchemy.url", f"sqlite:///{path.as_posix()}")
    # keep the app's JSON logging (env.py would otherwise apply alembic.ini's logging config)
    cfg.attributes["configure_logger"] = False
    command.upgrade(cfg, "head")


async def dispose() -> None:
    global _engine, _sessionmaker
    if _engine is not None:
        await _engine.dispose()
    _engine = None
    _sessionmaker = None
