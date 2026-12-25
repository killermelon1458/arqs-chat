package us.voidpoint.arqs.chat.ui.logic

import us.voidpoint.arqs.chat.contract.ConnectionProblem

fun connectionText(problem: ConnectionProblem): String = when (problem) {
    ConnectionProblem.Insecure ->
        "A secure connection to the server could not be made. This device or the server does not support " +
            "a compatible TLS version, or the certificate was rejected. Nothing is being sent or received."
    ConnectionProblem.Unreachable ->
        "The server cannot be reached. Nothing is being sent or received. The app will keep trying."
}
