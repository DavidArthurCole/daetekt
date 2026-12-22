package dev.detekt.api

/**
 * Any kind of notification which should be printed to the console.
 * For example when using the ktlint rule set, any change to
 * your kotlin file is a notification.
 */
class Notification(val message: String, val level: Level) {

    override fun equals(other: Any?): Boolean =
        other is Notification && message == other.message && level == other.level

    override fun hashCode(): Int = message.hashCode() * 31 + level.hashCode()

    /**
     * Level of severity of the notification
     */
    enum class Level {
        Info,
        Warning,
        Error,
    }

    override fun toString() = "$level: $message"
}
