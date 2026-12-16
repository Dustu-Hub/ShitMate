package com.music.shitmate.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.music.shitmate.R
import com.music.shitmate.data.model.ROW_ART_PX
import com.music.shitmate.data.model.Song
import com.music.shitmate.data.model.artworkAt
import com.music.shitmate.download.Downloads
import com.music.shitmate.download.SavedCollection
import com.music.shitmate.ui.icons.SfIcons
import com.music.shitmate.ui.icons.ShitMateIcons
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Hosts the Downloads custom collection creation sheet, the download destination
 * sheet, and the add-downloaded-songs sheet outside the root activity composable.
 */
@Composable
fun DownloadCollectionsModalsHost(
    createDownloadCollectionMode: Boolean?,
    onDismissCreateCollection: () -> Unit,
    downloadDestinationSongs: List<Song>?,
    downloadDestinationPreferCache: Boolean,
    onDismissDownloadDestination: () -> Unit,
    onStartDownloadIntoCollections: (songs: List<Song>, collectionIds: List<String>) -> Unit,
    addDownloadedSongsTarget: List<Song>?,
    onDismissAddDownloadedSongs: () -> Unit,
    savedCollections: Map<String, SavedCollection>,
    onNotice: (String) -> Unit,
) {
    val context = LocalContext.current
    val collectionsList = remember(savedCollections) { savedCollections.values.toList() }

    createDownloadCollectionMode?.let { initialPlaylist ->
        var downloadedTracks by remember { mutableStateOf<List<Song>>(emptyList()) }
        LaunchedEffect(Unit) {
            downloadedTracks = Downloads.getDownloadedSongs(context)
        }
        CreateDownloadCollectionSheet(
            initialPlaylist = initialPlaylist,
            availableSongs = downloadedTracks,
            onCreate = { title, playlist, selectedSongs ->
                val created = Downloads.createCustomCollection(title, playlist, selectedSongs)
                if (created != null) {
                    onNotice(context.getString(R.string.added_to_collection_notice, created.title))
                }
            },
            onDismiss = onDismissCreateCollection,
        )
    }

    downloadDestinationSongs?.let { targetSongs ->
        val preferCache = downloadDestinationPreferCache
        DownloadDestinationSheet(
            songs = targetSongs,
            collections = collectionsList,
            downloading = true,
            onConfirm = { selectedCollectionIds ->
                if (preferCache) Downloads.preferCachedCopy(targetSongs.map { it.videoId })
                onStartDownloadIntoCollections(targetSongs, selectedCollectionIds)
            },
            onCreateAndConfirm = { title, playlist ->
                if (preferCache) Downloads.preferCachedCopy(targetSongs.map { it.videoId })
                val created = Downloads.createCustomCollection(title, playlist)
                onStartDownloadIntoCollections(targetSongs, listOfNotNull(created?.id))
            },
            onDismiss = onDismissDownloadDestination,
        )
    }

    addDownloadedSongsTarget?.let { targetSongs ->
        DownloadDestinationSheet(
            songs = targetSongs,
            collections = collectionsList,
            downloading = false,
            onConfirm = { selectedCollectionIds ->
                Downloads.addSongsToCollections(selectedCollectionIds, targetSongs)
                if (selectedCollectionIds.size == 1) {
                    val title = savedCollections[selectedCollectionIds.first()]?.title.orEmpty()
                    if (title.isNotEmpty()) {
                        onNotice(context.getString(R.string.added_to_collection_notice, title))
                    }
                } else if (selectedCollectionIds.isNotEmpty()) {
                    onNotice(
                        context.getString(R.string.add_to_selected_plural, selectedCollectionIds.size),
                    )
                }
            },
            onCreateAndConfirm = { title, playlist ->
                val created = Downloads.createCustomCollection(title, playlist, targetSongs)
                if (created != null) {
                    onNotice(context.getString(R.string.added_to_collection_notice, created.title))
                }
            },
            onDismiss = onDismissAddDownloadedSongs,
        )
    }
}

/**
 * Lets the listener create a custom downloaded album or playlist right in Downloads
 * and optionally tick existing downloaded tracks to include in it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CreateDownloadCollectionSheet(
    initialPlaylist: Boolean,
    availableSongs: List<Song>,
    onCreate: (title: String, playlist: Boolean, selectedSongs: List<Song>) -> Unit,
    onDismiss: () -> Unit,
) {
    var title by remember { mutableStateOf("") }
    var playlist by remember(initialPlaylist) { mutableStateOf(initialPlaylist) }
    var selectedIds by remember { mutableStateOf(emptySet<String>()) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val focus = remember { FocusRequester() }
    var closing by remember { mutableStateOf(false) }

    val closeAfter: (() -> Unit) -> Unit = { action ->
        if (!closing) {
            closing = true
            focusManager.clearFocus()
            action()
            scope.launch { sheetState.hide() }.invokeOnCompletion { onDismiss() }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RectangleShape,
        containerColor = MaterialTheme.colorScheme.background,
        dragHandle = null,
        contentWindowInsets = { WindowInsets(0, 0, 0, 0) },
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = false),
    ) {
        BackHandler { closeAfter {} }
        LaunchedEffect(Unit) { focus.requestFocus() }

        val trimmed = title.trim()
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .imePadding(),
        ) {
            // Top bar
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .padding(horizontal = 6.dp),
            ) {
                IconButton(
                    onClick = { closeAfter {} },
                    modifier = Modifier.align(Alignment.CenterStart),
                ) {
                    Icon(SfIcons.Close, contentDescription = stringResource(R.string.close))
                }
                Text(
                    text = stringResource(R.string.create_album_or_playlist),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.align(Alignment.Center),
                )
                IconButton(
                    onClick = {
                        if (trimmed.isNotEmpty()) {
                            val chosen = availableSongs.filter { it.videoId in selectedIds }
                            closeAfter { onCreate(trimmed, playlist, chosen) }
                        }
                    },
                    enabled = trimmed.isNotEmpty(),
                    modifier = Modifier.align(Alignment.CenterEnd),
                ) {
                    Icon(
                        Icons.Rounded.Check,
                        contentDescription = stringResource(R.string.new_playlist),
                        tint = if (trimmed.isNotEmpty()) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
                    )
                }
            }

            Column(Modifier.padding(horizontal = 22.dp)) {
                // Playlist vs Album toggle
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    CollectionTypeTab(
                        label = stringResource(R.string.collection_type_playlist),
                        selected = playlist,
                        onClick = { playlist = true },
                        modifier = Modifier.weight(1f),
                    )
                    CollectionTypeTab(
                        label = stringResource(R.string.collection_type_album),
                        selected = !playlist,
                        onClick = { playlist = false },
                        modifier = Modifier.weight(1f),
                    )
                }

                Spacer(Modifier.height(16.dp))

                Box(
                    Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp))
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                ) {
                    if (title.isEmpty()) {
                        Text(
                            text = stringResource(R.string.collection_name_placeholder),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    BasicTextField(
                        value = title,
                        onValueChange = { title = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.titleMedium.copy(
                            color = MaterialTheme.colorScheme.onBackground,
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(
                            onDone = {
                                if (trimmed.isNotEmpty()) {
                                    val chosen = availableSongs.filter { it.videoId in selectedIds }
                                    closeAfter { onCreate(trimmed, playlist, chosen) }
                                }
                            },
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focus),
                    )
                }

                Spacer(Modifier.height(14.dp))
                Button(
                    onClick = {
                        val chosen = availableSongs.filter { it.videoId in selectedIds }
                        closeAfter { onCreate(trimmed, playlist, chosen) }
                    },
                    enabled = trimmed.isNotEmpty(),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                ) {
                    Text(
                        stringResource(if (playlist) R.string.new_playlist else R.string.new_album),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            }

            if (availableSongs.isNotEmpty()) {
                Spacer(Modifier.height(18.dp))
                HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outline)
                Text(
                    text = stringResource(R.string.select_downloaded_songs_optional).uppercase(Locale.getDefault()),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 22.dp, vertical = 12.dp),
                )
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    contentPadding = WindowInsets.navigationBars.asPaddingValues(),
                ) {
                    items(availableSongs, key = { it.localUri ?: it.videoId }) { song ->
                        val ticked = song.videoId in selectedIds
                        SelectableDownloadSongRow(
                            song = song,
                            selected = ticked,
                            onClick = {
                                selectedIds = if (ticked) selectedIds - song.videoId else selectedIds + song.videoId
                            },
                        )
                    }
                }
            }
        }
    }
}

/**
 * Lets the listener pick one or more downloaded albums / playlists when downloading
 * a song (or when adding already-downloaded songs), or create a new album / playlist inline.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadDestinationSheet(
    songs: List<Song>,
    collections: List<SavedCollection>,
    downloading: Boolean,
    onConfirm: (selectedCollectionIds: List<String>) -> Unit,
    onCreateAndConfirm: (title: String, playlist: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var creatingType by remember { mutableStateOf<Boolean?>(null) } // null = picker, true = playlist, false = album
    var newTitle by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    var closing by remember { mutableStateOf(false) }

    val closeAfter: (() -> Unit) -> Unit = { action ->
        if (!closing) {
            closing = true
            focusManager.clearFocus()
            action()
            scope.launch { sheetState.hide() }.invokeOnCompletion { onDismiss() }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RectangleShape,
        containerColor = MaterialTheme.colorScheme.background,
        dragHandle = null,
        contentWindowInsets = { WindowInsets(0, 0, 0, 0) },
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = false),
    ) {
        BackHandler {
            if (creatingType != null) {
                creatingType = null
                newTitle = ""
            } else {
                closeAfter {}
            }
        }

        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .imePadding(),
        ) {
            val creating = creatingType
            if (creating != null) {
                val focus = remember { FocusRequester() }
                LaunchedEffect(creating) { focus.requestFocus() }
                val trimmed = newTitle.trim()

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp)
                        .padding(horizontal = 6.dp),
                ) {
                    IconButton(
                        onClick = {
                            creatingType = null
                            newTitle = ""
                        },
                        modifier = Modifier.align(Alignment.CenterStart),
                    ) {
                        Icon(SfIcons.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                    Text(
                        text = stringResource(if (creating) R.string.new_playlist else R.string.new_album),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.align(Alignment.Center),
                    )
                    IconButton(
                        onClick = { if (trimmed.isNotEmpty()) closeAfter { onCreateAndConfirm(trimmed, creating) } },
                        enabled = trimmed.isNotEmpty(),
                        modifier = Modifier.align(Alignment.CenterEnd),
                    ) {
                        Icon(
                            Icons.Rounded.Check,
                            contentDescription = stringResource(if (downloading) R.string.download else R.string.add_to_playlist),
                            tint = if (trimmed.isNotEmpty()) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
                        )
                    }
                }

                Column(Modifier.padding(horizontal = 22.dp, vertical = 12.dp)) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp))
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                    ) {
                        if (newTitle.isEmpty()) {
                            Text(
                                text = stringResource(R.string.collection_name_placeholder),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        BasicTextField(
                            value = newTitle,
                            onValueChange = { newTitle = it },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.titleMedium.copy(
                                color = MaterialTheme.colorScheme.onBackground,
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(
                                onDone = {
                                    if (trimmed.isNotEmpty()) closeAfter { onCreateAndConfirm(trimmed, creating) }
                                },
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(focus),
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                    Button(
                        onClick = { closeAfter { onCreateAndConfirm(trimmed, creating) } },
                        enabled = trimmed.isNotEmpty(),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                    ) {
                        Text(
                            text = stringResource(if (downloading) R.string.download else R.string.add_to_playlist),
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                }
            } else {
                // Header top bar
                val confirmEnabled = downloading || selected.isNotEmpty()
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp)
                        .padding(horizontal = 6.dp),
                ) {
                    IconButton(
                        onClick = { closeAfter {} },
                        modifier = Modifier.align(Alignment.CenterStart),
                    ) {
                        Icon(SfIcons.Close, contentDescription = stringResource(R.string.close))
                    }
                    Text(
                        text = stringResource(
                            if (downloading) R.string.download_destination_title else R.string.add_to_album_or_playlist,
                        ),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.align(Alignment.Center),
                    )
                    IconButton(
                        onClick = { closeAfter { onConfirm(collections.filter { it.id in selected }.map { it.id }) } },
                        enabled = confirmEnabled,
                        modifier = Modifier.align(Alignment.CenterEnd),
                    ) {
                        Icon(
                            Icons.Rounded.Check,
                            contentDescription = stringResource(if (downloading) R.string.download else R.string.add_to_playlist),
                            tint = if (confirmEnabled) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
                        )
                    }
                }

                // Song / count preview
                val first = songs.firstOrNull()
                if (songs.size == 1 && first != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 22.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(52.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(SfIcons.MusicNote, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (first.thumbnailUrl != null) {
                                AsyncImage(
                                    model = first.thumbnailUrl.artworkAt(ROW_ART_PX),
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                        }
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = first.title,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = first.artist.ifBlank { stringResource(R.string.unknown_artist) },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outline)
                } else if (songs.size > 1) {
                    Text(
                        text = pluralStringResource(R.plurals.song_count_plural, songs.size, songs.size),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(horizontal = 22.dp, vertical = 14.dp),
                    )
                    HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outline)
                }

                // Quick 1-tap default option when downloading
                if (downloading) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { closeAfter { onConfirm(emptyList()) } }
                            .padding(horizontal = 22.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Rounded.Download,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.download_to_downloads_only),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = stringResource(R.string.download_to_downloads_only_subtitle),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outline)
                }

                // Create new Album / Playlist quick actions
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 22.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    QuickCreateOptionButton(
                        label = stringResource(R.string.new_album),
                        onClick = { creatingType = false },
                        modifier = Modifier.weight(1f),
                    )
                    QuickCreateOptionButton(
                        label = stringResource(R.string.new_playlist),
                        onClick = { creatingType = true },
                        modifier = Modifier.weight(1f),
                    )
                }

                if (collections.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.downloads).uppercase(Locale.getDefault()),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 22.dp, vertical = 8.dp),
                    )
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        contentPadding = WindowInsets.navigationBars.asPaddingValues(),
                    ) {
                        items(collections.sortedBy { it.title.lowercase(Locale.ROOT) }, key = { it.id }) { collection ->
                            val ticked = collection.id in selected
                            CollectionDestinationRow(
                                collection = collection,
                                selected = ticked,
                                onClick = {
                                    selected = if (ticked) selected - collection.id else selected + collection.id
                                },
                            )
                        }
                    }
                } else {
                    Text(
                        text = stringResource(R.string.no_local_playlists),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 22.dp, vertical = 12.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun CollectionTypeTab(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bg = if (selected) MaterialTheme.colorScheme.background else Color.Transparent
    val fg = if (selected) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.onSurfaceVariant
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = fg,
        )
    }
}

@Composable
private fun QuickCreateOptionButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(
            ShitMateIcons.Plus,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun CollectionDestinationRow(
    collection: SavedCollection,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 22.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (collection.playlist) SfIcons.MusicNote else Icons.Rounded.Album,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
            )
            collection.thumbnailUrl?.let { url ->
                AsyncImage(
                    model = url.artworkAt(ROW_ART_PX),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = collection.title,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val typeLabel = stringResource(
                if (collection.playlist) R.string.collection_type_playlist else R.string.collection_type_album,
            )
            val countLabel = pluralStringResource(
                R.plurals.song_count_plural,
                collection.videoIds.size,
                collection.videoIds.size,
            )
            Text(
                text = "$typeLabel · $countLabel",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            imageVector = if (selected) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
            contentDescription = null,
            tint = if (selected) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
            modifier = Modifier.size(22.dp),
        )
    }
}

@Composable
private fun SelectableDownloadSongRow(
    song: Song,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 22.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                SfIcons.MusicNote,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
            song.thumbnailUrl?.let { url ->
                AsyncImage(
                    model = url.artworkAt(ROW_ART_PX),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = song.title,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = song.artist.ifBlank { stringResource(R.string.unknown_artist) },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box(
            modifier = Modifier.size(24.dp).clip(CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (selected) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                contentDescription = null,
                tint = if (selected) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                modifier = Modifier.size(22.dp),
            )
        }
    }
}
