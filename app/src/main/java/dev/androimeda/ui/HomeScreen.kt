package dev.androimeda.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.androimeda.data.AndroidVersion
import dev.androimeda.data.Instance
import dev.androimeda.data.InstanceState
import dev.androimeda.engine.SystemStatus

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalSharedTransitionApi::class)
@Composable
fun HomeScreen(
    instances: List<Instance>,
    states: Map<String, InstanceState>,
    system: SystemStatus?,
    onCreate: (String, AndroidVersion) -> Unit,
    onStart: (String) -> Unit,
    onOpen: (String) -> Unit,
    onStop: (String) -> Unit,
    onRetry: (Instance) -> Unit,
    onDelete: (String) -> Unit,
    onRecheck: () -> Unit,
    sharedScope: SharedTransitionScope,
    animatedScope: AnimatedVisibilityScope,
) {
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val list = rememberLazyListState()
    val expandedFab by remember { derivedStateOf { list.firstVisibleItemIndex == 0 } }
    var creating by remember { mutableStateOf(false) }

    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text("Androimeda") },
                subtitle = { system?.let { Text(statusLine(it), maxLines = 1, overflow = TextOverflow.Ellipsis) } },
                scrollBehavior = scroll,
            )
        },
        floatingActionButton = {
            AnimatedVisibility(system?.ready == true, enter = scaleIn() + fadeIn(), exit = scaleOut() + fadeOut()) {
                ExtendedFloatingActionButton(
                    onClick = { creating = true },
                    expanded = expandedFab,
                    icon = { Icon(Icons.Rounded.Add, null) },
                    text = { Text("New Android") },
                )
            }
        },
    ) { padding ->
        LazyColumn(
            state = list,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = padding.calculateTopPadding() + 8.dp, bottom = padding.calculateBottomPadding() + 96.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            if (system != null && !system.ready) {
                item(key = "readiness") { ReadinessCard(system, onRecheck, Modifier.animateItem()) }
            }
            if (instances.isEmpty() && system?.ready == true) {
                item(key = "empty") { EmptyState(Modifier.animateItem()) }
            }
            items(instances, key = { it.id }) { inst ->
                with(sharedScope) {
                    InstanceCard(
                        inst = inst,
                        state = states[inst.id],
                        onStart = { onStart(inst.id) },
                        onOpen = { onOpen(inst.id) },
                        onStop = { onStop(inst.id) },
                        onRetry = { onRetry(inst) },
                        onDelete = { onDelete(inst.id) },
                        modifier = Modifier
                            .animateItem()
                            .sharedBounds(
                                rememberSharedContentState("instance-${inst.id}"),
                                animatedVisibilityScope = animatedScope,
                                resizeMode = SharedTransitionScope.ResizeMode.RemeasureToBounds,
                            ),
                    )
                }
            }
        }
    }

    if (creating) CreateSheet(onDismiss = { creating = false }, onCreate = { n, v -> creating = false; onCreate(n, v) })
}

private fun statusLine(s: SystemStatus) = when {
    !s.root -> "Root access needed"
    !s.binderfs -> "Kernel not supported"
    else -> listOfNotNull(s.manager, s.kernel?.substringBefore('-')?.let { "Linux $it" }).joinToString(" · ")
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalFoundationApi::class)
@Composable
private fun InstanceCard(
    inst: Instance,
    state: InstanceState?,
    onStart: () -> Unit,
    onOpen: () -> Unit,
    onStop: () -> Unit,
    onRetry: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var menu by remember { mutableStateOf(false) }
    val running = state is InstanceState.Running || state is InstanceState.Starting
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = if (running) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.extraLarge)
            .combinedClickable(
                onClick = { if (running) onOpen() else if (state == InstanceState.Stopped) onStart() },
                onLongClick = { menu = true },
            ),
    ) {
        Column(Modifier.padding(20.dp).animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec())) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(56.dp).clip(MaterialShapes.Cookie9Sided.toShape()).background(MaterialTheme.colorScheme.primary),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(inst.version.label, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onPrimary)
                }
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(inst.name, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    AnimatedContent(state.label(inst), transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "state") {
                        Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                    }
                }
                AnimatedContent(state?.javaClass, label = "action") {
                    when (state) {
                        InstanceState.Stopped -> FilledIconButton(onClick = onStart, modifier = Modifier.size(56.dp)) { Icon(Icons.Rounded.PlayArrow, "Start") }
                        is InstanceState.Running, InstanceState.Starting ->
                            FilledTonalIconButton(onClick = onStop, modifier = Modifier.size(56.dp)) { Icon(Icons.Rounded.PowerSettingsNew, "Power off") }
                        is InstanceState.Failed -> FilledTonalIconButton(onClick = onRetry, modifier = Modifier.size(56.dp)) { Icon(Icons.Rounded.Refresh, "Retry") }
                        else -> Spacer(Modifier.size(56.dp))
                    }
                }
            }
            if (state is InstanceState.Preparing) {
                Spacer(Modifier.height(16.dp))
                LinearWavyProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text("Delete") }, leadingIcon = { Icon(Icons.Rounded.Delete, null) }, onClick = { menu = false; onDelete() })
        }
    }
}

private fun InstanceState?.label(inst: Instance) = when (this) {
    is InstanceState.Preparing -> "$label · ${(progress * 100).toInt()}%"
    InstanceState.Stopped -> "Android ${inst.version.label} · ${inst.version.codename}"
    InstanceState.Starting -> "Booting…"
    is InstanceState.Running -> "Running · tap to open"
    is InstanceState.Failed -> message
    null -> ""
}

@Composable
private fun ReadinessCard(s: SystemStatus, onRecheck: () -> Unit, modifier: Modifier) {
    Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.errorContainer, modifier = modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Rounded.WarningAmber, null, tint = MaterialTheme.colorScheme.onErrorContainer)
            Text(
                when {
                    !s.root -> "Root access is required"
                    !s.binderfs -> "This kernel can't host Android"
                    else -> "Some tools are missing"
                },
                style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Text(
                when {
                    !s.root -> "Grant root to Androimeda in Magisk, KernelSU or APatch. The guest runs directly on your kernel, which needs root to set up."
                    !s.binderfs -> "Kernel ${s.kernel} was built without binderfs (CONFIG_ANDROID_BINDERFS). A kernel with it enabled is needed to give the guest its own system services."
                    else -> "Missing: ${s.missingTools.joinToString()}"
                },
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer,
            )
            TextButton(onClick = onRecheck, modifier = Modifier.align(Alignment.End)) { Text("Check again") }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun EmptyState(modifier: Modifier) {
    Column(modifier.fillMaxWidth().padding(vertical = 64.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(120.dp).clip(MaterialShapes.SoftBurst.toShape()).background(MaterialTheme.colorScheme.secondaryContainer))
        Spacer(Modifier.height(24.dp))
        Text("No Androids yet", style = MaterialTheme.typography.headlineSmall)
        Text("Create one to boot a full Android 16 on your phone", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
