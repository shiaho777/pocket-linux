package dev.pocketlinux.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketlinux.R
import dev.pocketlinux.core.Registry
import dev.pocketlinux.core.ShellSession

private val ConsoleBg = Color(0xFF0C0C0C)
private val ConsoleFg = Color(0xFFD4D4D4)
private val ConsoleAccent = Color(0xFF7BC96F)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConsoleScreen(systemId: String, onExit: () -> Unit) {
    val context = LocalContext.current
    val system = remember(systemId) { Registry.get(context).get(systemId) }
    val session = remember(systemId) {
        system?.let { ShellSession(context.applicationContext, it) }
    }

    DisposableEffect(session) {
        session?.start()
        onDispose { session?.close() }
    }

    val output by session?.output?.collectAsState() ?: remember { mutableStateOf("") }
    val running by session?.running?.collectAsState() ?: remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    val scroll = rememberScrollState()

    LaunchedEffect(output) { scroll.animateScrollTo(scroll.maxValue) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(system?.name ?: "console")
                        Text(
                            stringResource(
                                if (running) R.string.console_running else R.string.console_ended
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onExit) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    }
                },
                actions = {
                    TextButton(onClick = { session?.interrupt() }) {
                        Text("^C")
                    }
                    TextButton(onClick = { session?.sendEOF() }) {
                        Text("^D")
                    }
                    TextButton(onClick = { session?.clear() }) {
                        Text(stringResource(R.string.console_clear))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = ConsoleBg,
                    titleContentColor = ConsoleFg,
                    navigationIconContentColor = ConsoleFg,
                    actionIconContentColor = ConsoleAccent
                )
            )
        },
        containerColor = ConsoleBg
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding()
        ) {
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(scroll)
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Text(
                    output,
                    color = ConsoleFg,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    lineHeight = 18.sp
                )
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF161616))
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        fontFamily = FontFamily.Monospace,
                        color = ConsoleFg
                    ),
                    placeholder = {
                        Text(
                            stringResource(R.string.console_input_hint),
                            fontFamily = FontFamily.Monospace
                        )
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = {
                        session?.send(input)
                        input = ""
                    })
                )
                IconButton(onClick = {
                    session?.send(input)
                    input = ""
                }) {
                    Icon(
                        Icons.AutoMirrored.Filled.Send,
                        contentDescription = stringResource(R.string.console_send),
                        tint = ConsoleAccent
                    )
                }
            }
        }
    }
}
