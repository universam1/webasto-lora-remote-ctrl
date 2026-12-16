package dev.webasto.app

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext

// Message ids with arguments to text. Nested messages (labels, limit names) are resolved first.
fun Say.resolve(ctx: Context): String =
    ctx.getString(msg.id, *args.map { if (it is Say) it.resolve(ctx) else it }.toTypedArray())

fun List<Say>.resolve(ctx: Context): String = joinToString(" ") { it.resolve(ctx) }

@Composable
fun Say.text(): String = resolve(LocalContext.current)

@Composable
fun List<Say>.text(): String = resolve(LocalContext.current)
