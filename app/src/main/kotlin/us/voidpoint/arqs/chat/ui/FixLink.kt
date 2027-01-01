package us.voidpoint.arqs.chat.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.countdown
import us.voidpoint.arqs.chat.ui.logic.fixResultText

/** One contact's broken server link: one person gets a code, the other enters it. */
@Composable
fun FixLinkScreen(model: AppViewModel, id: ContactId) {
    val load by remember(id) { model.engine.contact(id) }.collectAsStateWithLifecycle(Load.Loading)
    val fixes by model.engine.linkFixes.collectAsStateWithLifecycle()
    val now by rememberNow()
    var working by remember { mutableStateOf(false) }
    fun run(command: Command<Unit>) {
        if (working) return
        working = true
        model.submitThen(command) { working = false }
    }
    Page("Fix link", model::back) { modifier ->
        Column(
            modifier.verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (val current = load) {
                Load.Loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                is Load.Failed -> Text("This contact is no longer available.")
                is Load.Data -> {
                    val contact = current.value
                    if (contact.trust != Trust.Verified || contact.blocked) {
                        Text(
                            if (contact.blocked) "You blocked this contact. Unblock first."
                            else "The trust between the two of you is gone, so you have to pair again with New contact.",
                        )
                    } else FixLinkContent(
                        contact.label, fixes.find { it.contact == id }, now, working,
                        onGetCode = { run(Command.GetLinkCode(id)) },
                        onEnterCode = { run(Command.EnterLinkCode(id, it)) },
                        onCancel = { run(Command.CancelLinkFix(id)) },
                        onDone = {
                            model.submit(Command.AcknowledgeLinkFix(id))
                            model.back()
                        },
                    )
                }
            }
        }
    }
}

@Composable
fun FixLinkContent(
    name: String, fix: LinkFix?, now: Instant, working: Boolean,
    onGetCode: () -> Unit, onEnterCode: (String) -> Unit, onCancel: () -> Unit, onDone: () -> Unit,
) {
    var entering by rememberSaveable { mutableStateOf(false) }
    var typed by rememberSaveable { mutableStateOf("") }
    val code = fix?.code
    val left = fix?.codeExpiresAt?.takeIf { now < it }?.let { countdown(it, now) }
    when {
        fix?.result == LinkFixResult.Fixed -> {
            Heading("Link fixed")
            Text("You and $name can write to each other again. Waiting messages are being sent.")
            WideButton("Done", onClick = onDone)
            return
        }
        fix?.checking == true -> {
            Heading("Checking the link")
            Text("The two apps are making sure that this is really $name. Keep ARQS Chat open on both phones.")
            LinearProgressIndicator(Modifier.fillMaxWidth())
            WideOutlinedButton("Cancel", onClick = onCancel)
            return
        }
    }
    fix?.result?.let { Text(fixResultText(it, name), color = MaterialTheme.colorScheme.error) }
    when {
        entering -> {
            Heading("Enter a code")
            Text("$name opens their chat with you, taps Fix link and then Get a code. Type that code here.")
            val ready = typed.isNotBlank() && !working
            val connect = { if (ready) onEnterCode(typed) }
            OutlinedTextField(
                typed, { typed = it.uppercase() }, Modifier.fillMaxWidth(), singleLine = true, label = { Label("Code") },
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Go,
                ),
                keyboardActions = KeyboardActions(onGo = { connect() }),
            )
            WideButton("Connect", enabled = ready, onClick = connect)
            TextButton(onClick = { entering = false }) { Label("Get a code instead") }
        }
        code != null && left != null -> {
            TimedHeading("Your code", left)
            SelectionContainer {
                Text(
                    code, Modifier.semantics { contentDescription = "Code " + code.toList().joinToString(" ") },
                    fontSize = 40.sp, letterSpacing = 4.sp, fontFamily = FontFamily.Monospace,
                )
            }
            Text(
                "Tell $name this code, for example on the phone. $name opens their chat with you, taps Fix link, then " +
                    "Enter a code. Keep ARQS Chat open on both phones.",
            )
            Note("It works once.")
            val context = LocalContext.current
            WideOutlinedButton("Copy code") { copyText(context, "ARQS Chat link code", code, sensitive = true) }
            WideOutlinedButton("Stop using this code", onClick = onCancel)
            TextButton(onClick = { entering = true }) { Label("Enter a code instead") }
        }
        else -> {
            if (code != null) Text("The code ran out. Get a new one.")
            Text(
                "Use this when messages between you and $name no longer arrive. You already trust each other, so you " +
                    "don't have to pair again: one of you gets a code, the other enters it. Your chat stays as it is.",
            )
            WideButton("Get a code", enabled = !working, onClick = onGetCode)
            WideOutlinedButton("Enter a code", enabled = !working) { entering = true }
            if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
}
