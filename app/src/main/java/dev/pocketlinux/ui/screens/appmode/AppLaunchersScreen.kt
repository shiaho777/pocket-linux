package dev.pocketlinux.ui.screens.appmode

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items as lazyListItems
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketlinux.appmode.AppCategory
import dev.pocketlinux.appmode.AppLauncher
import dev.pocketlinux.appmode.DefaultAppLaunchers

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppLaunchersScreen(
    distroId: String,
    systemId: String?,
    onLaunchApp: (appCommand: String) -> Unit,
    onBackClick: () -> Unit
) {
    val defaultApps = remember(distroId, systemId) {
        DefaultAppLaunchers.forSystem(distroId, systemId)
    }

    var customApps by remember { mutableStateOf<List<AppLauncher>>(emptyList()) }
    val allApps = defaultApps + customApps

    val categories = remember(allApps) {
        listOf(null) + allApps.map { it.category }.distinct()
    }
    var selectedCategory by remember { mutableStateOf<AppCategory?>(null) }
    val filteredApps = remember(allApps, selectedCategory) {
        if (selectedCategory == null) allApps else allApps.filter { it.category == selectedCategory }
    }

    var showAddDialog by remember { mutableStateOf(false) }
    var newAppName by remember { mutableStateOf("") }
    var newAppCommand by remember { mutableStateOf("") }
    var newAppEmoji by remember { mutableStateOf("📦") }
    var nameError by remember { mutableStateOf(false) }
    var commandError by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("应用模式", fontWeight = FontWeight.SemiBold)
                        Text(
                            "直接启动单个 Linux 应用",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBackClick) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = {
                    newAppName = ""; newAppCommand = ""; newAppEmoji = "📦"
                    nameError = false; commandError = false
                    showAddDialog = true
                }
            ) {
                Icon(Icons.Default.Add, contentDescription = "添加自定义应用")
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {

            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = MaterialTheme.shapes.medium
            ) {
                Text(
                    text = "💡 应用模式跳过完整桌面，直接在轻量 WM 中启动选定应用，启动更快、资源占用更少",
                    modifier = Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }

            if (categories.size > 2) {
                LazyRow(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    lazyListItems(categories) { cat ->
                        FilterChip(
                            selected = selectedCategory == cat,
                            onClick = { selectedCategory = if (selectedCategory == cat) null else cat },
                            label = { Text(cat?.label ?: "全部") }
                        )
                    }
                }
            }

            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 140.dp),
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp),
                contentPadding = PaddingValues(bottom = 80.dp, top = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(filteredApps, key = { it.id }) { app ->
                    AppCard(
                        app = app,
                        onClick = { onLaunchApp(app.command) }
                    )
                }
            }
        }
    }

    if (showAddDialog) {
        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            title = { Text("添加自定义应用") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = newAppEmoji,
                        onValueChange = { newAppEmoji = it.take(4) },
                        label = { Text("图标（表情符号）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = newAppName,
                        onValueChange = { newAppName = it; nameError = false },
                        label = { Text("应用名称") },
                        singleLine = true,
                        isError = nameError,
                        supportingText = if (nameError) ({ Text("请输入应用名称") }) else null,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = newAppCommand,
                        onValueChange = { newAppCommand = it; commandError = false },
                        label = { Text("Shell 命令") },
                        placeholder = { Text("例如: gimp 或 firefox --no-sandbox") },
                        singleLine = true,
                        isError = commandError,
                        supportingText = if (commandError) ({ Text("请输入要运行的命令") }) else null,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = "命令在 Linux 容器内的 /bin/sh 中执行，可使用 || 语法提供备选命令",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        nameError = newAppName.isBlank()
                        commandError = newAppCommand.isBlank()
                        if (!nameError && !commandError) {
                            val newApp = AppLauncher(
                                id = "custom-${System.currentTimeMillis()}",
                                name = newAppName.trim(),
                                command = newAppCommand.trim(),
                                iconEmoji = newAppEmoji.trim().ifBlank { "📦" },
                                distroId = distroId,
                                systemId = systemId,
                                category = AppCategory.OTHER
                            )
                            customApps = customApps + newApp
                            showAddDialog = false
                        }
                    }
                ) { Text("添加") }
            },
            dismissButton = {
                TextButton(onClick = { showAddDialog = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun AppCard(
    app: AppLauncher,
    onClick: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = app.iconEmoji,
                fontSize = 40.sp,
                textAlign = TextAlign.Center
            )
            Text(
                text = app.name,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = MaterialTheme.shapes.small
            ) {
                Text(
                    text = app.category.label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
            Button(
                onClick = onClick,
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
            ) {
                Text("启动", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}
