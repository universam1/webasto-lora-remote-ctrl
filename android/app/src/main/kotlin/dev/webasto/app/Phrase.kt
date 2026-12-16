package dev.webasto.app

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext

// A text before it is put into words: a string resource with arguments, plain text or a joined list. The logic of the
// screens returns phrases, so it needs no Context and the tests resolve them against the real string files.
sealed interface Phrase {
    class Res(@StringRes val id: Int, val args: List<Any> = emptyList()) : Phrase
    class Plain(val text: String) : Phrase
    class Join(val sep: String, val parts: List<Phrase>) : Phrase
}

fun phrase(@StringRes id: Int, vararg args: Any): Phrase = Phrase.Res(id, args.toList())

fun plain(text: String): Phrase = Phrase.Plain(text)

val NO_PHRASE: Phrase = Phrase.Plain("")

// get turns a resource id and its arguments (phrases already resolved) into text.
fun Phrase.resolve(get: (Int, Array<Any>) -> String): String = when (this) {
    is Phrase.Plain -> text
    is Phrase.Join -> parts.joinToString(sep) { it.resolve(get) }
    is Phrase.Res -> get(id, Array(args.size) { i -> (args[i] as? Phrase)?.resolve(get) ?: args[i] })
}

fun Phrase.text(ctx: Context): String = resolve { id, a -> ctx.getString(id, *a) }

@Composable
fun Phrase.text(): String {
    LocalConfiguration.current
    return text(LocalContext.current)
}
