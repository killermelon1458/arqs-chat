package us.voidpoint.arqs.chat.ui.logic

import us.voidpoint.arqs.chat.contract.ConnectionProblem
import us.voidpoint.arqs.chat.core.connect.connectionFailureText

fun connectionText(problem: ConnectionProblem): String =
    connectionFailureText(problem) + " Nothing is being sent or received. The app will keep trying."
