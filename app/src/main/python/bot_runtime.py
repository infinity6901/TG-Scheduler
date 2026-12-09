"""Helpers available to hosted Python bots.

Usage from a user script::

    import bot_runtime

    while not bot_runtime.should_stop():
        ...  # do work

    # Optional: register an object with a stop() method (e.g. a long-polling client),
    # so the host can shut it down immediately when the bot is switched off.
    # bot_runtime.register(bot)

Environment variables provided per bot: ``BOT_ID``, ``BOT_NAME``, ``BOT_WORK_DIR``,
``BOT_DATA_DIR`` (use this for SQLite/state files), ``BOT_EXTRA_DIR`` and every key from the
bot's ``.env`` file.
"""

import bot_host


def should_stop():
    """True once the user (or the host) has requested this bot to stop."""
    return bot_host._should_stop()


def register(bot_object):
    """Registers an object whose ``stop()`` method is called when the bot is stopped."""
    bot_host._register(bot_object)


def log(level, text):
    """Writes a line to the bot's in-app log console."""
    bot_host._log(level, text)


def data_dir():
    return bot_host._current_env().get("BOT_DATA_DIR", "")


def work_dir():
    return bot_host._current_env().get("BOT_WORK_DIR", "")
