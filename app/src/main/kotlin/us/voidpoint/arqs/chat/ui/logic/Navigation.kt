package us.voidpoint.arqs.chat.ui.logic

import java.util.UUID
import us.voidpoint.arqs.chat.contract.*

/** The pages of the main settings. Their names are saved, so they stay as they are. */
enum class Section { Profile, Appearance, Notifications, Privacy, Files, Server, Limits, Updates, Diagnostics, About, License, Notices }

sealed interface Screen {
    data object Conversations : Screen
    data object Search : Screen
    data object NewChat : Screen
    data object Settings : Screen
    data class SettingsOf(val section: Section) : Screen
    /** What downloads by itself: in one chat, or without [id] in all of them. */
    data class Downloads(val id: ConversationId?, val group: Boolean) : Screen
    /** Choosing the chat for what another app shared. */
    data object ShareTo : Screen
    data class Chat(
        val id: ConversationId, val contact: ContactId, val target: MessageId? = null, val targetOrder: Long? = null,
    ) : Screen
    data class Contact(val id: ContactId) : Screen
    data class ChatSettings(val contact: ContactId) : Screen
    data class ChatConnection(val contact: ContactId) : Screen
    data class Group(val id: ConversationId, val target: MessageId? = null, val targetOrder: Long? = null) : Screen
    data class GroupDetails(val id: ConversationId) : Screen
    data class GroupSettings(val id: ConversationId) : Screen
    data class NewGroup(val preselected: List<ContactId> = emptyList()) : Screen
    data class FixLink(val contact: ContactId) : Screen
    data class Pairing(val session: SessionId) : Screen
}

/** Only opaque local IDs are saved across process death; never pairing data or message text. */
fun encode(screen: Screen): String = when (screen) {
    Screen.Conversations -> "list"
    Screen.Search -> "search"
    Screen.NewChat -> "new"
    Screen.Settings -> "settings"
    is Screen.SettingsOf -> "settings/${screen.section.name}"
    is Screen.Downloads -> listOfNotNull("downloads", if (screen.group) "group" else "chat", screen.id?.value).joinToString("/")
    // Not found again after the process ended, as what was shared is gone then.
    Screen.ShareTo -> "share"
    is Screen.Chat -> listOfNotNull("chat", screen.id.value, screen.contact.value, screen.target?.value, screen.targetOrder).joinToString("/")
    is Screen.Contact -> "contact/${screen.id.value}"
    is Screen.ChatSettings -> "chatsettings/${screen.contact.value}"
    is Screen.ChatConnection -> "connection/${screen.contact.value}"
    is Screen.Group -> listOfNotNull("group", screen.id.value, screen.target?.value, screen.targetOrder).joinToString("/")
    is Screen.GroupDetails -> "groupinfo/${screen.id.value}"
    is Screen.GroupSettings -> "groupsettings/${screen.id.value}"
    is Screen.NewGroup -> (listOf("newgroup") + screen.preselected.map { it.value }).joinToString("/")
    is Screen.FixLink -> "fixlink/${screen.contact.value}"
    is Screen.Pairing -> "pairing/${screen.session.value}"
}

fun decode(value: String): Screen? = runCatching {
    val parts = value.split('/')
    fun id(index: Int) = UUID.fromString(parts[index])
    when (parts[0]) {
        "list" -> Screen.Conversations
        "search" -> Screen.Search
        "new" -> Screen.NewChat
        "settings" -> Section.entries.find { it.name == parts.getOrNull(1) }?.let(Screen::SettingsOf) ?: Screen.Settings
        "downloads" -> Screen.Downloads(if (parts.size > 2) ConversationId(id(2)) else null, parts[1] == "group")
        "chat" -> Screen.Chat(ConversationId(id(1)), ContactId(id(2)), if (parts.size > 3) MessageId(id(3)) else null, parts.getOrNull(4)?.toLong())
        "contact" -> Screen.Contact(ContactId(id(1)))
        "chatsettings" -> Screen.ChatSettings(ContactId(id(1)))
        "connection" -> Screen.ChatConnection(ContactId(id(1)))
        "group" -> Screen.Group(ConversationId(id(1)), if (parts.size > 2) MessageId(id(2)) else null, parts.getOrNull(3)?.toLong())
        "groupinfo" -> Screen.GroupDetails(ConversationId(id(1)))
        "groupsettings" -> Screen.GroupSettings(ConversationId(id(1)))
        "newgroup" -> Screen.NewGroup((1 until parts.size).map { ContactId(id(it)) })
        "fixlink" -> Screen.FixLink(ContactId(id(1)))
        "pairing" -> Screen.Pairing(SessionId(id(1)))
        else -> null
    }
}.getOrNull()
