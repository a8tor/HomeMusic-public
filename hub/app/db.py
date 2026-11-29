"""SQLite (WAL) engine, async sessions and Alembic migrations on startup."""

from __future__ import annotations

import asyncio
from collections.abc import AsyncIterator, Awaitable, Callable
from contextlib import AsyncExitStack, asynccontextmanager
from pathlib import Path
from sqlite3 import SQLITE_BUSY

from sqlalchemy import event
from sqlalchemy.exc import OperationalError
from sqlalchemy.ext.asyncio import AsyncEngine, AsyncSession, async_sessionmaker, create_async_engine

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
    # File-backed SQLite in WAL mode supports many readers and one writer at a time.
    # Writer contention is handled by busy_timeout (60 s) and the retries in session_scope().
    # Sharing one connection under asyncio serializes statements and interleaves session transactions.
    _engine = create_async_engine(
        f"sqlite+aiosqlite:///{path.as_posix()}",
        connect_args={"timeout": 30},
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


async def _retry_sqlite_busy[T](operation: Callable[[], Awaitable[T]]) -> T:
    try:
        return await operation()
    except OperationalError as first_error:
        if not sqlite_busy(first_error):
            raise
        for attempt in range(5):
            await asyncio.sleep(0.1 * 2**attempt)
            try:
                return await operation()
            except OperationalError as retry_error:
                if not sqlite_busy(retry_error):
                    raise
        raise first_error


@asynccontextmanager
async def session_scope() -> AsyncIterator[AsyncSession]:
    """Commit on success without replaying the caller's block on any error."""
    async with AsyncExitStack() as stack:
        async def open_session() -> AsyncSession:
            return await stack.enter_async_context(sessionmaker()())

        s = await _retry_sqlite_busy(open_session)
        try:
            yield s
            # A new session after rollback would commit none of this session's work.
            await s.commit()
        except BaseException as error:
            try:
                await _retry_sqlite_busy(s.rollback)
            except Exception as cleanup_error:
                error.add_note(f"Session rollback failed: {cleanup_error!r}")
            try:
                await stack.aclose()
            except Exception as cleanup_error:
                error.add_note(f"Session close failed: {cleanup_error!r}")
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
