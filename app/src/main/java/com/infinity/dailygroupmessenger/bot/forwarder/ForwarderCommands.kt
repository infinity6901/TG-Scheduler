package com.infinity.dailygroupmessenger.bot.forwarder

/** What an admin asked the forwarder to do from chat (`/fwd …`, `/backfill …`). */
sealed class FwdCommand {
    object Status : FwdCommand()
    object Pause : FwdCommand()
    object Resume : FwdCommand()
    object Cancel : FwdCommand()
    object Restart : FwdCommand()
    data class Reset(val source: String) : FwdCommand()
    data class Backfill(val request: BackfillRequest) : FwdCommand()

    /** [key] null lists the keys. */
    data class SetSetting(val key: String?, val value: String) : FwdCommand()

    /** [action] is `list`, `add`, `remove` or `set`. */
    data class Sources(val action: String, val refs: List<String>) : FwdCommand()

    /** Blank [ref] shows the target; `here` means the poster bot the command came through. */
    data class Target(val ref: String) : FwdCommand()

    /** [action] is `count`, `approve` or `stop`; [amount] 0 means all. */
    data class Joins(val action: String, val amount: Int) : FwdCommand()
    data class Invalid(val message: String) : FwdCommand()
}

object ForwarderCommands {

    fun isForwarderCommand(text: String): Boolean {
        val first = text.trim().substringBefore(' ').substringBefore('@').lowercase()
        return first == "/fwd" || first == "/backfill"
    }

    fun parse(text: String): FwdCommand {
        val parts = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val command = parts.firstOrNull()?.substringBefore('@')?.lowercase() ?: return FwdCommand.Status
        val args = parts.drop(1)
        return when (command) {
            "/backfill" -> parseBackfill(args)
            "/fwd" -> parseFwd(args)
            else -> FwdCommand.Invalid("Unknown forwarder command.")
        }
    }

    private fun parseFwd(args: List<String>): FwdCommand {
        val sub = args.firstOrNull()?.lowercase() ?: return FwdCommand.Status
        val rest = args.drop(1)
        return when (sub) {
            "status" -> FwdCommand.Status
            "pause" -> FwdCommand.Pause
            "resume" -> FwdCommand.Resume
            "cancel" -> FwdCommand.Cancel
            "restart" -> FwdCommand.Restart
            "reset" -> FwdCommand.Reset(rest.firstOrNull().orEmpty())
            "backfill" -> parseBackfill(rest)
            "set" -> FwdCommand.SetSetting(
                rest.firstOrNull()?.let(ForwarderSettings::normalizeKey),
                rest.drop(1).joinToString(" ")
            )
            "source", "sources" -> parseSources(rest)
            "target" -> FwdCommand.Target(rest.firstOrNull().orEmpty())
            "joins" -> parseJoins(rest)
            else -> FwdCommand.Invalid("Unknown /fwd command '$sub'.")
        }
    }

    private fun parseSources(rest: List<String>): FwdCommand {
        val action = rest.firstOrNull()?.lowercase() ?: return FwdCommand.Sources("list", emptyList())
        val refs = rest.drop(1).flatMap { it.split(',', ';') }.map { it.trim() }.filter { it.isNotEmpty() }
        return when {
            action !in setOf("add", "remove", "set") -> FwdCommand.Invalid("Use /fwd source add|remove|set …")
            refs.isEmpty() -> FwdCommand.Invalid("Name at least one channel: /fwd source $action @channel")
            else -> FwdCommand.Sources(action, refs)
        }
    }

    private fun parseJoins(rest: List<String>): FwdCommand {
        return when (rest.firstOrNull()?.lowercase()) {
            null, "count" -> FwdCommand.Joins("count", 0)
            "stop" -> FwdCommand.Joins("stop", 0)
            "approve" -> {
                val amount = rest.getOrNull(1)?.lowercase()
                when {
                    amount == "all" -> FwdCommand.Joins("approve", 0)
                    amount?.toIntOrNull()?.let { it > 0 } == true -> FwdCommand.Joins("approve", amount.toInt())
                    else -> FwdCommand.Invalid("Give an amount: /fwd joins approve 50 or approve all.")
                }
            }
            else -> FwdCommand.Invalid("Use count, approve <N|all> or stop.")
        }
    }

    private fun parseBackfill(args: List<String>): FwdCommand {
        var spec = ""
        var from = ""
        var to = ""
        var fromId = ""
        var toId = ""
        var source = ""
        var reset = false
        var dry = false
        for (token in args) {
            val key = token.substringBefore('=', "").lowercase()
            val value = token.substringAfter('=', "")
            when {
                key == "from" -> from = value
                key == "to" -> to = value
                key == "from_id" -> fromId = value
                key == "to_id" -> toId = value
                key == "source" -> source = value
                token.equals("reset", true) -> reset = true
                token.equals("dry", true) || token.equals("dry-run", true) || token.equals("dryrun", true) -> dry = true
                '=' !in token && spec.isEmpty() -> spec = token
                else -> return FwdCommand.Invalid("Did not understand '$token'.")
            }
        }
        return when (val parsed = BackfillParser.parse(spec, from, to, fromId, toId, source, reset, dry)) {
            is BackfillParser.Result.Ok -> FwdCommand.Backfill(parsed.request)
            is BackfillParser.Result.Error -> FwdCommand.Invalid(parsed.message)
        }
    }
}
