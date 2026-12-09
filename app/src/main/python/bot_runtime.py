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
bot's ``.env`` file. ``import bot_host`` exposes the same helpers.
"""

import bot_host


def should_stop():
    """True once the user (or the host) has requested this bot to stop."""
    return bot_host.should_stop()


def register(bot_object):
    """Registers an object whose ``stop()`` method is called when the bot is stopped."""
    bot_host._register(bot_object)


def log(text, level="INFO"):
    """Writes a line to the bot's in-app log console."""
    bot_host.log(text, level)


def data_dir():
    return bot_host.data_dir()


def work_dir():
    return bot_host.work_dir()
