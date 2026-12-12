@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.github.notebook.android

import android.Manifest
import android.os.Bundle
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.animation.core.animate
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import io.github.notebook.android.data.NoteEntity
import io.github.notebook.android.data.NoteSummary
import io.github.notebook.android.data.TodoStepEntity
import io.github.notebook.android.data.FolderEntity
import io.github.notebook.android.data.TagEntity
import io.github.notebook.android.data.AssetEntity
import io.github.notebook.android.voice.TranscriptCommitEvent
import io.github.notebook.android.voice.VoiceAudioFormatters
import io.github.notebook.android.voice.VoiceRecorder
import io.github.notebook.android.voice.VoiceRecordingOverlay
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import coil.compose.AsyncImage
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.github.notebook.android.reminder.Reminders
import io.github.notebook.android.sync.CAPTURE_SECTION_ID
import io.github.notebook.android.sync.INBOX_NAME
import io.github.notebook.android.sync.SyncRepository
import io.github.notebook.android.sync.NoteSaveState
import io.github.notebook.android.sync.NoteRevisionSummary
import io.github.notebook.android.sync.HostKeyChangedException
import io.github.notebook.android.sync.HostKeyConfirmationRequiredException
import io.github.notebook.android.sync.describeSyncError
import io.github.notebook.android.ui.NotebookTheme
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest
import java.text.DateFormat
import java.util.*
import kotlin.math.roundToInt
import android.text.method.LinkMovementMethod
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.util.TypedValue
import android.widget.TextView
import io.noties.markwon.Markwon
import io.noties.markwon.SoftBreakAddsNewLinePlugin
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin
import io.noties.markwon.ext.tables.TablePlugin
import io.github.notebook.android.update.AppUpdateViewModel
import io.github.notebook.android.update.DownloadProgress
import io.github.notebook.android.update.UpdatePhase
import io.github.notebook.android.tts.TtsPhase
import io.github.notebook.android.tts.TtsPlayer
import io.github.notebook.android.tts.TtsReaderBar
import io.github.notebook.android.tts.TtsMiniPlayer
import io.github.notebook.android.tts.SpokenSpan
import io.github.notebook.android.tts.sourceOffsetAt
import io.github.notebook.android.tts.TtsText
import io.github.notebook.android.tts.installSpeakMenu

class MainActivity : ComponentActivity() {
    private val repository get() = (application as NotebookApp).repository
    private val notificationTarget=mutableStateOf<String?>(null)
    private val incomingShare=mutableStateOf<IncomingShare?>(null)
    private val ttsOpenTarget=mutableStateOf<String?>(null)
    private val voiceOpenTarget=mutableStateOf<String?>(null)
    private val activeNoteTracker=mutableStateOf<String?>(null)
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        Reminders.createChannel(this)
        io.github.notebook.android.ui.Appearance.load(this)
        val libraries = (application as NotebookApp).libraries
        notificationTarget.value=noteIdFromIntent(intent)
        if(intent?.getBooleanExtra(VoiceRecorder.EXTRA_EXPAND_VOICE_OVERLAY,false)==true)VoiceRecorder.setExpanded(true)
        if(state==null)incomingShare.value=incomingShareFromIntent(intent)
        setContent { NotebookTheme { Box(Modifier.fillMaxSize()){
            val library by libraries.current.collectAsState()
            key(library.id) {
            NotebookScreen(
                repo=library.repository,
                notificationNoteId=notificationTarget.value,
                onNotificationConsumed={notificationTarget.value=null},
                incoming=incomingShare.value,
                onIncomingHandled={incomingShare.value=null},
                ttsOpenNoteId=ttsOpenTarget.value,
                onTtsOpenHandled={ttsOpenTarget.value=null},
                voiceOpenNoteId=voiceOpenTarget.value,
                onVoiceOpenHandled={voiceOpenTarget.value=null},
                onActiveNoteChanged={activeNoteTracker.value=it},
            )
            }
            TtsMiniPlayer(onOpenNote={ttsOpenTarget.value=it},onSpeedChosen={repository.saveTtsSettings(repository.ttsSettings().copy(speed=it))})
            VoiceRecordingOverlay(currentOpenNoteId=activeNoteTracker.value,onOpenNote={voiceOpenTarget.value=it})
        } } }
    }
    override fun onNewIntent(intent:Intent){
        super.onNewIntent(intent)
        setIntent(intent)
        notificationTarget.value=noteIdFromIntent(intent)
        if(intent.getBooleanExtra(VoiceRecorder.EXTRA_EXPAND_VOICE_OVERLAY,false))VoiceRecorder.setExpanded(true)
        incomingShareFromIntent(intent)?.let{incomingShare.value=it}
    }
    override fun onStart(){super.onStart();repository.requestForegroundSync()}
    override fun onStop(){repository.onAppBackgrounded();super.onStop()}
}

/** Files or text handed to Notebook through "Open with" or "Share". */
internal data class IncomingShare(val uris:List<android.net.Uri>,val text:String?,val subject:String?)

internal fun incomingShareFromIntent(intent:Intent?):IncomingShare?{
    intent?:return null
    return when(intent.action){
        Intent.ACTION_VIEW->intent.data?.takeIf{it.scheme=="content"||it.scheme=="file"}?.let{IncomingShare(listOf(it),null,null)}
        Intent.ACTION_SEND->{
            @Suppress("DEPRECATION") val stream=intent.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM)
            val text=intent.getStringExtra(Intent.EXTRA_TEXT)?.takeIf(String::isNotBlank)
            if(stream==null&&text==null)null else IncomingShare(listOfNotNull(stream),if(stream==null)text else null,intent.getStringExtra(Intent.EXTRA_SUBJECT))
        }
        Intent.ACTION_SEND_MULTIPLE->{
            @Suppress("DEPRECATION") val streams=intent.getParcelableArrayListExtra<android.net.Uri>(Intent.EXTRA_STREAM).orEmpty()
            streams.takeIf{it.isNotEmpty()}?.let{IncomingShare(it,null,null)}
        }
        else->null
    }
}

/** Only app-local page links are accepted; every resulting id is still authorized in NotebookScreen. */
internal fun noteIdFromIntent(intent:Intent?):String?{
    intent?.getStringExtra("noteId")?.takeIf(String::isNotBlank)?.let{return it}
    return noteIdFromAppLink(intent?.dataString)
}

internal fun noteIdFromAppLink(rawUri:String?):String?{
    val uri=runCatching{rawUri?.let { java.net.URI(it) }}.getOrNull()?:return null
    val path=uri.path?.removePrefix("/")?.takeIf(String::isNotBlank)?:return null
    return path.takeIf{uri.scheme=="notebook"&&uri.host=="page"&&!it.contains('/')}
}

/** A single policy used by lists, notifications, references and deep links. */
internal fun canExposeNote(note:NoteSummary?,encryptedUnlocked:Boolean,isEncrypted:(NoteSummary)->Boolean):Boolean=
    note!=null&&(!isEncrypted(note)||encryptedUnlocked)

internal fun visibleReferenceNotes(notes:List<NoteSummary>,currentId:String,encryptedUnlocked:Boolean,isEncrypted:(NoteSummary)->Boolean):List<NoteSummary> =
    notes.filter{it.id!=currentId&&it.deletedAt==null&&it.itemType=="note"&&canExposeNote(it,encryptedUnlocked,isEncrypted)}

internal enum class Destination(val title:String,val newItemType:String?="note") { Today("今天","todo"), Important("重要","todo"), Todos("全部待办","todo"), Completed("已完成",null), All("全部笔记"), Unfiled("未分类"), Conflicts("同步冲突"), Trash("回收站",null) }

internal fun newItemDraft(destination:Destination,folder:FolderEntity?,folderId:String?,tagId:String?,endOfToday:Long,id:String=UUID.randomUUID().toString()):NoteEntity {
    val itemType=when(folder?.type){"todoList"->"todo";"noteFolder","encryptedFolder"->"note";else->destination.newItemType?:"note"}
    return NoteEntity(id,itemType=itemType,important=itemType=="todo"&&destination==Destination.Important,dueAt=endOfToday.takeIf{itemType=="todo"&&destination==Destination.Today},folderId=folderId,folderName=folder?.name?:"未分类",tagIds=tagId.orEmpty(),viewMode="text")
}

internal fun swipeDeleteTargetOffset(offsetPx:Float,actionWidthPx:Float,velocityPxPerSecond:Float):Float {
    if(actionWidthPx<=0f)return 0f
    val shouldOpen=velocityPxPerSecond< -500f||
        (velocityPxPerSecond<=500f&&offsetPx<=-actionWidthPx*.35f)
    return if(shouldOpen)-actionWidthPx else 0f
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun NotebookScreen(repo:SyncRepository,notificationNoteId:String?=null,onNotificationConsumed:()->Unit={},incoming:IncomingShare?=null,onIncomingHandled:()->Unit={},ttsOpenNoteId:String?=null,onTtsOpenHandled:()->Unit={},voiceOpenNoteId:String?=null,onVoiceOpenHandled:()->Unit={},onActiveNoteChanged:(String?)->Unit={}) {
    val loadedNotes: List<NoteSummary>? by repo.notes.collectAsState(initial = null)
    val all = loadedNotes
    if (all == null) {
        Box(
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
            contentAlignment = Alignment.Center,
        ) {
            CircularProgressIndicator()
        }
        return
    }
    val folders by repo.folders.collectAsState(initial=emptyList())
    val tags by repo.tags.collectAsState(initial=emptyList())
    val saveError by repo.saveError.collectAsState()
    val scope=rememberCoroutineScope(); val context=LocalContext.current
    val focusManager=androidx.compose.ui.platform.LocalFocusManager.current
    val keyboardController=androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val drawer=rememberDrawerState(DrawerValue.Closed)
    var destination by rememberSaveable {
        val startInTodos = context.getSharedPreferences("editor_preferences", 0).getBoolean("startInTodos", false)
        mutableStateOf(
            if (startInTodos && all.any { it.isOpenTodo() && !repo.isEncrypted(it) }) Destination.Todos
            else Destination.All
        )
    }
    var folderId by rememberSaveable{mutableStateOf<String?>(null)}
    var tagId by rememberSaveable{mutableStateOf<String?>(null)};var manage by remember{mutableStateOf<String?>(null)}
    var query by rememberSaveable{mutableStateOf("")};var searchAllScope by rememberSaveable{mutableStateOf(false)};var matchingNoteIds by remember{mutableStateOf<Set<String>?>(null)}; var editing by remember{mutableStateOf<NoteEntity?>(null)};var startInEditMode by rememberSaveable{mutableStateOf(false)};var loadingNoteId by remember{mutableStateOf<String?>(null)}
    var initialReaderSearch by remember{mutableStateOf<String?>(null)}
    val homeHolder=androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    var activeDocumentId by rememberSaveable{mutableStateOf<String?>(null)}
    LaunchedEffect(Unit){if(activeDocumentId!=null&&editing==null){repo.flushAll();val restored=repo.loadNote(activeDocumentId!!);if(restored!=null&&!repo.isEncrypted(restored))editing=restored else{activeDocumentId=null;folderId=null;startInEditMode=false}}}
    LaunchedEffect(editing?.id){onActiveNoteChanged(editing?.id);editing?.let{activeDocumentId=it.id;NoteNavigationHistory(context).visited(it.id)}}
    var encryptedUnlocked by remember{mutableStateOf(false)}
    var cardOrigin by remember{mutableStateOf<androidx.compose.ui.geometry.Rect?>(null)}
    var predictiveProgress by remember{mutableFloatStateOf(0f)}
    val documentStack=remember{mutableListOf<Pair<String,Boolean>>()}
    val editorSurfaces=rememberSaveable(saver=EditorSurfaceStatesSaver){mutableMapOf<String,EditorSurfaceState>()}
    fun surfaceFor(id:String)=editorSurfaces.getOrPut(id){EditorSurfaceState()}
    fun closeDocument(){
        if(android.os.Looper.myLooper()!=android.os.Looper.getMainLooper()){android.os.Handler(android.os.Looper.getMainLooper()).post{closeDocument()};return}
        editing?.id?.let{editorSurfaces.remove(it)}
        focusManager.clearFocus();keyboardController?.hide()
        predictiveProgress=0f
        initialReaderSearch=null
        if(documentStack.isEmpty()){editing=null;activeDocumentId=null;startInEditMode=false}
        else {val previous=documentStack.removeAt(documentStack.lastIndex);scope.launch{val note=repo.loadNote(previous.first);editing=note?.takeIf{!repo.isEncrypted(it)||encryptedUnlocked};startInEditMode=previous.second}}
    }
    var syncOverview by rememberSaveable { mutableStateOf(false) }
    var showSettings by rememberSaveable{mutableStateOf(false)};var syncNowRequest by rememberSaveable{mutableStateOf(false)}; var status by remember{mutableStateOf<String?>(null)}
    var syncing by remember{mutableStateOf(false)};var changedKey by remember{mutableStateOf<HostKeyChangedException?>(null)};var newKey by remember{mutableStateOf<HostKeyConfirmationRequiredException?>(null)}
    var showAllFolders by remember{mutableStateOf(false)};var showAllTags by remember{mutableStateOf(false)}
    var pendingEncryptedFolder by remember{mutableStateOf<String?>(null)};var pendingPrivateNoteId by remember{mutableStateOf<String?>(null)};var pendingPrivateStartInEditMode by remember{mutableStateOf(false)};var deviceCredentialInProgress by remember{mutableStateOf(false)}
    val encryptedUnlocker=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()){result->deviceCredentialInProgress=false;if(result.resultCode==android.app.Activity.RESULT_OK){encryptedUnlocked=true;pendingEncryptedFolder?.let{folderId=it;tagId=null;destination=Destination.All};pendingEncryptedFolder=null;scope.launch{drawer.close()}}else{pendingEncryptedFolder=null;pendingPrivateNoteId=null;pendingPrivateStartInEditMode=false;status="需要验证设备凭据才能查看私密内容"}}
    LaunchedEffect(folders,encryptedUnlocked){if(!encryptedUnlocked&&folders.firstOrNull{it.id==folderId}?.type=="encryptedFolder")folderId=null}
    val configuredTablet=LocalConfiguration.current.screenWidthDp>=840
    var documentTabletMode by rememberSaveable{mutableStateOf<Boolean?>(null)}
    val isTablet=if(editing!=null||activeDocumentId!=null)documentTabletMode?:configuredTablet else configuredTablet
    LaunchedEffect(editing?.id,activeDocumentId){if(editing!=null&&documentTabletMode==null)documentTabletMode=configuredTablet else if(editing==null&&activeDocumentId==null)documentTabletMode=null}
    val drawerScroll=androidx.compose.foundation.rememberScrollState()
    val appUpdate:AppUpdateViewModel=viewModel()
    val updateLifecycleOwner=LocalLifecycleOwner.current
    DisposableEffect(updateLifecycleOwner,appUpdate){val observer=LifecycleEventObserver{_,event->if(event==Lifecycle.Event.ON_RESUME)appUpdate.checkForUpdate()};updateLifecycleOwner.lifecycle.addObserver(observer);if(updateLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))appUpdate.checkForUpdate();onDispose{updateLifecycleOwner.lifecycle.removeObserver(observer)}}
    UpdatePrompt(appUpdate)
    var pendingImport by remember{mutableStateOf<List<android.net.Uri>?>(null)}
    val textImporter=rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()){uris->if(uris.isNotEmpty())pendingImport=uris}
    var showAi by remember{mutableStateOf(false)};var aiNoteId by remember{mutableStateOf<String?>(null)}
    fun lockPrivateContent(){
        encryptedUnlocked=false
        documentStack.clear()
        pendingEncryptedFolder=null
        pendingPrivateNoteId=null
        pendingPrivateStartInEditMode=false
        deviceCredentialInProgress=false
        VoiceRecorder.state.value.noteId?.let{recId->if(all.firstOrNull{it.id==recId}?.let(repo::isEncrypted)==true)VoiceRecorder.setExpanded(false)}
        if(editing?.let(repo::isEncrypted)==true){editing=null;activeDocumentId=null;startInEditMode=false}
        if(folders.firstOrNull{it.id==folderId}?.type=="encryptedFolder"){folderId=null;tagId=null;destination=Destination.All}
    }
    fun requestPrivateUnlock(folder:String?=null,noteId:String?=null,startEditing:Boolean=false){
        val manager=context.getSystemService(android.content.Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
        if(!manager.isDeviceSecure){status="请先在手机系统设置中设置锁屏密码或指纹";return}
        pendingEncryptedFolder=folder
        pendingPrivateNoteId=noteId
        pendingPrivateStartInEditMode=startEditing
        deviceCredentialInProgress=true
        encryptedUnlocker.launch(manager.createConfirmDeviceCredentialIntent("解锁私密笔记","验证手机锁屏密码或指纹后查看锁定内容"))
    }
    fun openNote(id:String,startEditing:Boolean=false){
        if(android.os.Looper.myLooper()!=android.os.Looper.getMainLooper()){android.os.Handler(android.os.Looper.getMainLooper()).post{openNote(id,startEditing)};return}
        focusManager.clearFocus()
        if(loadingNoteId!=null)return
        val summary=all.firstOrNull{it.id==id}
        if(summary==null){status="笔记不存在或已被删除";return}
        if(!canExposeNote(summary,encryptedUnlocked,repo::isEncrypted)){
            requestPrivateUnlock(repo.encryptedFolderId(summary),id,startEditing)
            return
        }
        loadingNoteId=id
        val opening=editing==null&&!startEditing
        scope.launch{runCatching{repo.loadNote(id)}.onSuccess{note->
            if(note!=null&&(!repo.isEncrypted(note)||encryptedUnlocked)){
                // Read the page and its last reading position, and render the
                // Markdown off the main thread before the open motion starts, so
                // the first frame is the real page at the place it was left.
                if(opening)runCatching{prepareReader(context,repo,note)}
                editing?.takeIf{it.id!=note.id}?.let{documentStack.add(it.id to startInEditMode)};startInEditMode=startEditing;editing=note}
            else if(note!=null)requestPrivateUnlock(repo.encryptedFolderId(note),id,startEditing)
            else status="笔记不存在或已被删除"
        }.onFailure{status="无法加载笔记：${it.localizedMessage}"};loadingNoteId=null}
    }
    fun createChild(parent:NoteEntity){
        val draft=NoteEntity(UUID.randomUUID().toString(),folderId=parent.folderId,folderName=parent.folderName,parentPageId=parent.id,sortOrder=(all.filter{it.parentPageId==parent.id}.maxOfOrNull{it.sortOrder}?:0.0)+1000.0,viewMode="text")
        if(repo.isEncrypted(parent))repo.encryptedFolderId(parent)?.let{repo.markEncrypted(draft.id,it)}
        repo.markUnsaved(draft.id);documentStack.add(parent.id to false);editing=draft;startInEditMode=true
    }
    LaunchedEffect(encryptedUnlocked,pendingPrivateNoteId){
        if(encryptedUnlocked){
            val id=pendingPrivateNoteId?:return@LaunchedEffect
            val startEditing=pendingPrivateStartInEditMode
            pendingPrivateNoteId=null
            pendingPrivateStartInEditMode=false
            openNote(id,startEditing)
        }
    }
    var searchResult by remember{mutableStateOf<io.github.notebook.android.sync.NoteSearchResult?>(null)}
    LaunchedEffect(query, encryptedUnlocked, all.size){
        if(query.isBlank()){searchResult=null;matchingNoteIds=null;searchAllScope=false}
        else{
            delay(180)
            val searchable=all.filter{it.deletedAt==null&&canExposeNote(it,encryptedUnlocked,repo::isEncrypted)}
            val result=runCatching{repo.searchNotes(query,searchable,tags)}.getOrElse{status="搜索失败：${it.localizedMessage}";null}
            searchResult=result;matchingNoteIds=result?.ids?.toSet()?:emptySet()
            // Remember a query once the user pauses on it.
            if(result!=null&&result.ids.isNotEmpty()){delay(1_500);repo.rememberSearch(query)}
        }
    }
    // "打开笔记" in the floating read-aloud player: leave whatever screen is up and show the note being read.
    LaunchedEffect(ttsOpenNoteId){ttsOpenNoteId?.let{id->
        showAi=false;showSettings=false;syncNowRequest=false;syncOverview=false;manage=null
        if(editing?.id!=id)openNote(id)
        onTtsOpenHandled()
    }}
    LaunchedEffect(voiceOpenNoteId){voiceOpenNoteId?.let{id->
        showAi=false;showSettings=false;syncNowRequest=false;syncOverview=false;manage=null
        if(editing?.id!=id)openNote(id)
        onVoiceOpenHandled()
    }}
    LaunchedEffect(notificationNoteId,all){notificationNoteId?.let{id->
        all.firstOrNull{it.id==id}?.let{target->
            destination=if(target.itemType=="todo")Destination.Today else Destination.All
            folderId=null
            tagId=null
            openNote(id)
            onNotificationConsumed()
        }
    }}
    fun runSync(){
        if(syncing)return
        syncing=true
        scope.launch{
            changedKey=null;newKey=null;status="正在同步…"
            try{
                repo.sync{status=it}
                status=repo.syncCompletionMessage()
            }catch(error:kotlinx.coroutines.CancellationException){
                status="同步已取消";throw error
            }catch(error:Exception){
                when(error){
                    is HostKeyConfirmationRequiredException->{newKey=error;status="首次连接需要确认服务器身份"}
                    is HostKeyChangedException->{changedKey=error;status="服务器主机密钥发生变化，需要你确认"}
                    else->status="同步失败：${describeSyncError(error)}"
                }
            }finally{syncing=false}
        }
    }
    newKey?.let{key->AlertDialog(onDismissRequest={newKey=null},icon={Icon(Icons.Default.Security,null)},title={Text("确认服务器身份")},text={Column(verticalArrangement=Arrangement.spacedBy(8.dp)){Text("首次连接不会自动信任服务器。请将下面的 SHA-256 指纹与桌面端或服务器管理员提供的值核对，确认一致后再继续。");Text(key.actual,style=MaterialTheme.typography.bodySmall)}},confirmButton={Button({repo.trustHostKey(key.actual);newKey=null;runSync()}){Text("指纹一致，信任并继续")}},dismissButton={TextButton({newKey=null}){Text("取消")}})}
    changedKey?.let{change->AlertDialog(onDismissRequest={changedKey=null},icon={Icon(Icons.Default.Security,null)},title={Text("服务器身份已变化")},text={Column(verticalArrangement=Arrangement.spacedBy(8.dp)){Text("确认这是你的服务器后，可以信任新的主机指纹并继续同步。");Text("原指纹\n${change.expected}",style=MaterialTheme.typography.bodySmall);Text("新指纹\n${change.actual}",style=MaterialTheme.typography.bodySmall)}},confirmButton={Button({repo.trustHostKey(change.actual);changedKey=null;runSync()}){Text("信任并继续")}},dismissButton={TextButton({changedKey=null}){Text("取消")}})}

    val privacyLifecycleOwner=LocalLifecycleOwner.current
    DisposableEffect(privacyLifecycleOwner){
        val observer=LifecycleEventObserver{_,event->
            if(event==Lifecycle.Event.ON_STOP&&!deviceCredentialInProgress)lockPrivateContent()
        }
        privacyLifecycleOwner.lifecycle.addObserver(observer)
        onDispose{privacyLifecycleOwner.lifecycle.removeObserver(observer)}
    }

    pendingImport?.let{uris->ImportTargetDialog(uris.size,folders.filter{it.type=="noteFolder"||(it.type=="encryptedFolder"&&encryptedUnlocked)},folderId,editing?.takeIf{it.itemType!="todo"},{pendingImport=null}){folder,parent->
        pendingImport=null
        scope.launch{runCatching{repo.importFiles(uris,folder,parent?.id)}.onSuccess{report->status=report.message;if(report.imported.size==1&&parent==null){startInEditMode=false;editing=report.imported.first()}}.onFailure{status="导入失败：${it.localizedMessage}"}}
    }}
    incoming?.let{share->IncomingSheet(repo,share,folders.filter{it.type=="noteFolder"||(it.type=="encryptedFolder"&&encryptedUnlocked)},all.filter{it.deletedAt==null&&it.itemType!="todo"&&canExposeNote(it,encryptedUnlocked,repo::isEncrypted)},onDismiss=onIncomingHandled){inbox,folder,parent->
        onIncomingHandled()
        scope.launch{
            runCatching{
                val target=if(inbox)repo.inboxFolder() else folder
                val text=share.text
                if(text!=null)SyncRepository.ImportReport(listOf(repo.importSharedText(text,share.subject,target,parent?.id)),emptyList())
                else repo.importFiles(share.uris,target,parent?.id)
            }.onSuccess{report->
                status=if(inbox)"${report.message}，在“待处理”里" else report.message
                if(!inbox&&report.imported.size==1){startInEditMode=false;editing=report.imported.first()}
            }.onFailure{status="导入失败：${it.localizedMessage}"}
        }
    }}
    if(showAi){io.github.notebook.android.ai.AiAssistantScreen(repo,aiNoteId,{markdown,modifier->MarkdownView(markdown,modifier)},onOpenNote={id->showAi=false;openNote(id)},onBack={showAi=false});return}
    if (showSettings) {
        SettingsFlow(
            repo = repo,
            startWithSync = syncNowRequest,
            startAtOverview = syncOverview || syncNowRequest,
            onBack = { showSettings = false; syncNowRequest = false; syncOverview = false },
            manage = { kind, back -> ManagementScreen(kind, repo, folders, tags, all, back) },
            encryptedUnlocked = encryptedUnlocked,
        )
        return
    }
    manage?.let{kind->ManagementScreen(kind,repo,folders,tags,all){manage=null};return}

    fun select(d:Destination,folder:String?=null,tag:String?=null){destination=d;folderId=folder;tagId=tag;searchAllScope=false;scope.launch{drawer.close()}}
    fun openEncrypted(folder:String){if(encryptedUnlocked){select(Destination.All,folder)}else{requestPrivateUnlock(folder);scope.launch{drawer.close()}}}
    var todayKey by remember{mutableStateOf(Calendar.getInstance().get(Calendar.DAY_OF_YEAR) to Calendar.getInstance().get(Calendar.YEAR))}
    LaunchedEffect(Unit){while(true){delay(60_000);val now=Calendar.getInstance();todayKey=now.get(Calendar.DAY_OF_YEAR) to now.get(Calendar.YEAR)}}
    val endOfToday=remember(todayKey){Calendar.getInstance().apply{set(Calendar.HOUR_OF_DAY,23);set(Calendar.MINUTE,59);set(Calendar.SECOND,59);set(Calendar.MILLISECOND,999)}.timeInMillis}
    val visible=remember(all,folders,tagId,folderId,destination,encryptedUnlocked,endOfToday,query,matchingNoteIds,searchAllScope){all.filter { n ->
        val encrypted=repo.isEncrypted(n);val selectedFolderType=folders.firstOrNull{it.id==folderId}?.type
        if(query.isNotBlank()&&searchAllScope){
            return@filter n.deletedAt==null&&(!encrypted||encryptedUnlocked)&&matchingNoteIds?.contains(n.id)==true
        }
        val section=when {
            tagId!=null -> !encrypted&&n.deletedAt==null&&n.tagIds.split(',').contains(tagId)
            folderId!=null&&selectedFolderType=="encryptedFolder" -> encryptedUnlocked&&n.deletedAt==null&&repo.encryptedFolderId(n)==folderId
            folderId!=null -> !encrypted&&n.deletedAt==null&&n.folderId==folderId&&(if(selectedFolderType=="todoList")n.itemType=="todo"&&n.completedAt==null else n.itemType=="note")
            destination==Destination.Today -> !encrypted&&n.itemType=="todo"&&n.deletedAt==null&&n.completedAt==null&&(n.dueAt?:Long.MAX_VALUE)<=endOfToday
            destination==Destination.Important -> !encrypted&&n.itemType=="todo"&&n.deletedAt==null&&n.completedAt==null&&n.important
            destination==Destination.Todos -> !encrypted&&n.isOpenTodo()
            destination==Destination.Completed -> !encrypted&&n.itemType=="todo"&&n.deletedAt==null&&n.completedAt!=null
            destination==Destination.All -> (!encrypted||(encryptedUnlocked&&query.isNotBlank()))&&(n.itemType=="note"||query.isNotBlank())&&n.deletedAt==null
            destination==Destination.Unfiled -> !encrypted&&n.itemType=="note"&&n.deletedAt==null&&n.folderId==null
            destination==Destination.Conflicts -> !encrypted&&n.conflict
            else -> n.deletedAt!=null&&(!encrypted||encryptedUnlocked)
        }
        section&&(query.isBlank()||matchingNoteIds?.contains(n.id)==true)
    }}
    val drawerItems:@Composable ColumnScope.()->Unit={
            Text("Notebook",Modifier.padding(20.dp,24.dp,16.dp,12.dp),style=MaterialTheme.typography.headlineSmall,fontWeight=FontWeight.SemiBold)
            Text("TODO",Modifier.padding(horizontal=20.dp,vertical=6.dp),style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            DrawerRow("今天",Icons.Default.Today,destination==Destination.Today&&folderId==null,all.count{it.itemType=="todo"&&it.deletedAt==null&&it.completedAt==null&&(it.dueAt?:Long.MAX_VALUE)<=endOfToday}){select(Destination.Today)}
            DrawerRow("重要",Icons.Default.Star,destination==Destination.Important&&folderId==null,all.count{it.itemType=="todo"&&it.deletedAt==null&&it.completedAt==null&&it.important}){select(Destination.Important)}
            DrawerRow("全部待办",Icons.Default.Checklist,destination==Destination.Todos&&folderId==null,all.count{it.itemType=="todo"&&it.deletedAt==null&&it.completedAt==null}){select(Destination.Todos)}
            DrawerRow("已完成",Icons.Default.TaskAlt,destination==Destination.Completed&&folderId==null,all.count{it.itemType=="todo"&&it.deletedAt==null&&it.completedAt!=null}){select(Destination.Completed)}
            Row(Modifier.fillMaxWidth().padding(20.dp,18.dp,12.dp,6.dp)){Text("提醒文件夹",Modifier.weight(1f),style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant);Text("管理",Modifier.clickable{manage="todoList"},style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.primary)}
            folders.filter{it.type=="todoList"}.sortedBy{it.sortOrder}.forEach{f->DrawerRow(f.name,Icons.Default.ListAlt,folderId==f.id,all.count{it.itemType=="todo"&&it.deletedAt==null&&it.completedAt==null&&it.folderId==f.id}){select(Destination.Todos,f.id)}}
            HorizontalDivider(Modifier.padding(vertical=8.dp))
            Text("笔记",Modifier.padding(horizontal=20.dp,vertical=6.dp),style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            DrawerRow("全部笔记",Icons.Default.Inbox,destination==Destination.All&&folderId==null,all.count{it.itemType=="note"&&it.deletedAt==null}){select(Destination.All)}
            DrawerRow("未分类",Icons.Default.Description,destination==Destination.Unfiled&&folderId==null){select(Destination.Unfiled)}
            DrawerRow("同步冲突",Icons.Default.Warning,destination==Destination.Conflicts&&folderId==null){select(Destination.Conflicts)}
            DrawerRow("回收站",Icons.Default.Delete,destination==Destination.Trash&&folderId==null){select(Destination.Trash)}
            Row(Modifier.fillMaxWidth().padding(20.dp,18.dp,12.dp,6.dp)){Text("文件夹",Modifier.weight(1f),style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant);Text("管理",Modifier.clickable{manage="folder"},style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.primary)}
            val noteFolders=folders.filter{it.type=="noteFolder"}.sortedBy{it.sortOrder};noteFolders.take(if(showAllFolders)noteFolders.size else 6).forEach{f->DrawerRow(f.name,Icons.Default.Folder,folderId==f.id,all.count{it.itemType=="note"&&it.deletedAt==null&&it.folderId==f.id}){select(Destination.All,f.id)}}
            if(noteFolders.size>6)Text(if(showAllFolders)"收起文件夹" else "查看全部文件夹（${noteFolders.size}）",Modifier.fillMaxWidth().clickable{showAllFolders=!showAllFolders}.padding(start=28.dp,top=6.dp,bottom=8.dp),style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.primary)
            Row(Modifier.fillMaxWidth().padding(20.dp,18.dp,12.dp,6.dp),verticalAlignment=Alignment.CenterVertically){
                Text("私密文件夹",Modifier.weight(1f),style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                if(encryptedUnlocked){
                    Text("立即锁定",Modifier.clickable{lockPrivateContent();status="私密内容已锁定";scope.launch{drawer.close()}}.padding(end=6.dp),style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.primary)
                }
                Icon(if(encryptedUnlocked)Icons.Default.LockOpen else Icons.Default.Lock,null,Modifier.size(16.dp),tint=MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val encryptedFolders=folders.filter{it.type=="encryptedFolder"}.sortedBy{it.sortOrder};if(encryptedFolders.isNotEmpty()){if(!encryptedUnlocked)DrawerRow("点击解锁私密内容",Icons.Default.Lock,false){openEncrypted(encryptedFolders.first().id)}else encryptedFolders.forEach{f->DrawerRow(f.name,Icons.Default.Lock,folderId==f.id,all.count{it.deletedAt==null&&repo.encryptedFolderId(it)==f.id}){openEncrypted(f.id)}}}
            Row(Modifier.fillMaxWidth().padding(20.dp,18.dp,12.dp,6.dp)){Text("标签",Modifier.weight(1f),style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant);Text("管理",Modifier.clickable{manage="tag"},style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.primary)}
            tags.take(if(showAllTags)tags.size else 6).forEach{tag->DrawerRow(tag.name,Icons.Default.Label,tagId==tag.id){select(Destination.All,tag=tag.id)}}
            if(tags.size>6)Text(if(showAllTags)"收起标签" else "查看全部标签（${tags.size}）",Modifier.fillMaxWidth().clickable{showAllTags=!showAllTags}.padding(start=28.dp,top=6.dp,bottom=8.dp),style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(20.dp));HorizontalDivider();DrawerRow("AI 助手",Icons.Default.AutoAwesome,false){aiNoteId=null;showAi=true;scope.launch{drawer.close()}};DrawerRow("设置",Icons.Default.Settings,false){showSettings=true;scope.launch{drawer.close()}};Spacer(Modifier.height(12.dp))
    }
    fun createAndStartVoiceNote(){
        val folder=folders.firstOrNull{it.id==folderId}?.takeIf{it.type!="todoList"}
        val defaultTitle="语音速记 "+java.text.SimpleDateFormat("M月d日 HH:mm",Locale.CHINA).format(Date())
        val draft=NoteEntity(UUID.randomUUID().toString(),title=defaultTitle,itemType="note",folderId=folder?.id,folderName=folder?.name?:"未分类",tagIds=tagId.orEmpty(),viewMode="text")
        if(folder?.type=="encryptedFolder")repo.markEncrypted(draft.id,folder.id)
        cardOrigin=null;startInEditMode=true;editing=draft
        scope.launch{
            runCatching{repo.save(draft)}
            val tagNames=tags.filter{it.id in draft.tagIds.split(',')}.map{it.name}
            val recentTitles=all.filter{it.deletedAt==null&&!repo.isEncrypted(it)}.take(15).map{it.title}
            val hotwords=VoiceAudioFormatters.extractHotwords(draft.title,draft.folderName,tagNames,recentTitles)
            VoiceRecorder.start(context,draft,hotwords=hotwords,startExpanded=false)
        }
    }
    val homeVoicePermission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()){granted->
        if(granted)createAndStartVoiceNote() else status="未获得麦克风权限，无法开始语音速记"
    }
    fun launchHomeVoiceNote(){
        val hasPerm=ContextCompat.checkSelfPermission(context,Manifest.permission.RECORD_AUDIO)==android.content.pm.PackageManager.PERMISSION_GRANTED||VoiceRecorder.testPcmSourceOverride!=null
        if(hasPerm)createAndStartVoiceNote() else homeVoicePermission.launch(Manifest.permission.RECORD_AUDIO)
    }
    val openAiForNote:(NoteEntity)->Unit={note->aiNoteId=note.id;showAi=true}
    val mainContent:@Composable ()->Unit={
        homeHolder.SaveableStateProvider("home"){ReferenceHome(
            notes=visible,all=all,folders=folders,tags=tags,repo=repo,destination=destination,folderId=folderId,tagId=tagId,
            query=query,onQuery={query=it},searchOrder=searchResult?.ids,searchSnippets=searchResult?.snippets.orEmpty(),searchTerms=searchResult?.terms.orEmpty(),loadingId=loadingNoteId,status=status?.takeIf(String::isNotBlank),syncing=syncing,error=saveError,
            onOpen={id->
                initialReaderSearch=if(query.isNotBlank())(searchResult?.terms?.firstOrNull()?:query.trim().takeIf(String::isNotEmpty)) else null
                openNote(id)
            },
            onCreate={
                initialReaderSearch=null
                val folder=folders.firstOrNull{it.id==folderId}
                val draft=newItemDraft(destination,folder,folderId,tagId,endOfToday)
                if(folder?.type=="encryptedFolder")repo.markEncrypted(draft.id,folder.id)
                repo.markUnsaved(draft.id);cardOrigin=null;startInEditMode=true;editing=draft
            },onQuickWrite={
                val draft = newItemDraft(Destination.All, null, CAPTURE_SECTION_ID, null, endOfToday)
                    .copy(folderName = INBOX_NAME)
                repo.markUnsaved(draft.id)
                cardOrigin = null
                startInEditMode = true
                editing = draft
            },onSyncOverview={syncOverview=true;showSettings=true},onQuickTodo={
                val draft = newItemDraft(Destination.Todos, null, null, null, endOfToday)
                repo.markUnsaved(draft.id)
                cardOrigin = null
                startInEditMode = true
                editing = draft
            },
            onSelect={d,f,t->select(d,f,t)},
            onNavigation={scope.launch{drawer.open()}},
            onSettings={showSettings=true},
            onSync={if(repo.hasRemoteConfiguration())runSync() else {syncNowRequest=true;showSettings=true}},
            onOpenSyncSettings={syncOverview=true;showSettings=true},
            onImport={textImporter.launch(io.github.notebook.android.data.TextImport.MIME_TYPES)},
            onVoiceNote={launchHomeVoiceNote()},
            onAiAssistant={aiNoteId=null;showAi=true},
            onStatus={status=it},
            onCardBounds={cardOrigin=it},
            encryptedUnlocked=encryptedUnlocked,
            onLockPrivate={lockPrivateContent();status="私密内容已锁定"},
            onUnlockPrivate={folders.firstOrNull{it.type=="encryptedFolder"}?.let{requestPrivateUnlock(it.id)}},
            searchAllScope=searchAllScope,
            onSearchAllScope={searchAllScope=it},
            globalMatchCount=matchingNoteIds?.size?:0,
            onCreateChild={id->cardOrigin=null;scope.launch{repo.loadNote(id)?.let{createChild(it)}}},
            onHierarchyOpen={cardOrigin=null;openNote(it)},
            tabletEditor=if(isTablet){{editing?.let{note->key(note.id){EditorPane(note,repo,surfaceFor(note.id),initiallyEditing=startInEditMode,encryptedUnlocked=encryptedUnlocked,initialSearchQuery=initialReaderSearch,onOpenNote={initialReaderSearch=null;openNote(it)},onNewChild={createChild(it)},onEditModeChanged={startInEditMode=it},onOpenAiForNote=openAiForNote,onDone={closeDocument()})}}?:EmptyNotes("选择一篇笔记","在左侧打开笔记开始阅读")}}else null
        )}
    }
    if(isTablet)PermanentNavigationDrawer(drawerContent={PermanentDrawerSheet(Modifier.width(280.dp),drawerContainerColor=MaterialTheme.colorScheme.surfaceVariant){Column(Modifier.fillMaxHeight().verticalScroll(drawerScroll).testTag("drawer-scroll"),content=drawerItems)}},content=mainContent)
    else {
        var displayed by remember{mutableStateOf<Pair<NoteEntity,Boolean>?>(null)}
        if(!encryptedUnlocked&&displayed?.first?.let(repo::isEncrypted)==true)displayed=null
        editing?.let{displayed=it to startInEditMode}
        Box(Modifier.fillMaxSize()){
            Box(Modifier.fillMaxSize().then(if(editing!=null)Modifier.clearAndSetSemantics{}else Modifier)){
                ModalNavigationDrawer(drawerState=drawer,drawerContent={ModalDrawerSheet(Modifier.width(300.dp),drawerContainerColor=MaterialTheme.colorScheme.surfaceVariant){Column(Modifier.fillMaxHeight().verticalScroll(drawerScroll).testTag("drawer-scroll"),content=drawerItems)}},content=mainContent)
            }
            DocumentContainer(editing!=null,cardOrigin,predictiveProgress){displayed?.let{(note,edit)->key(note.id){Editor(note,repo,surfaceFor(note.id),edit,encryptedUnlocked,initialReaderSearch,{initialReaderSearch=null;openNote(it)},{closeDocument()},{predictiveProgress=it},{createChild(it)},{startInEditMode=it},openAiForNote)}}}
        }
    }

}

@Composable private fun DrawerRow(label:String,icon:androidx.compose.ui.graphics.vector.ImageVector,selected:Boolean,count:Int?=null,onClick:()->Unit){NavigationDrawerItem(label={Row{Text(label);Spacer(Modifier.weight(1f));count?.let{Text(it.toString(),style=MaterialTheme.typography.labelMedium)}}},icon={Icon(icon,null)},selected=selected,onClick=onClick,modifier=Modifier.padding(horizontal=8.dp,vertical=1.dp))}

@Composable private fun SyncStatusCard(status:String?,syncing:Boolean,onRetry:()->Unit){
    val message=status?:return
    val failed=message.startsWith("同步失败")
    Card(Modifier.fillMaxWidth().padding(start=12.dp,end=12.dp,bottom=4.dp).testTag("sync-status"),colors=CardDefaults.cardColors(containerColor=when{failed->MaterialTheme.colorScheme.errorContainer;syncing->MaterialTheme.colorScheme.secondaryContainer;else->MaterialTheme.colorScheme.primaryContainer})){Row(Modifier.padding(horizontal=12.dp,vertical=8.dp),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){if(syncing)CircularProgressIndicator(Modifier.size(18.dp),strokeWidth=2.dp)else Icon(if(failed)Icons.Default.ErrorOutline else Icons.Default.CheckCircle,if(failed)"同步失败" else "同步状态",tint=if(failed)MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary);Text(message,Modifier.weight(1f),style=MaterialTheme.typography.bodySmall);if(failed)TextButton(onRetry,modifier=Modifier.minimumInteractiveComponentSize()){Text("重试")}}}
}

internal data class VisibleNoteTreeRow(val note:NoteSummary,val depth:Int,val hasChildren:Boolean)

internal fun flattenNoteTree(notes:List<NoteSummary>,expanded:Map<String,Boolean>):List<VisibleNoteTreeRow>{
    val byId=notes.associateBy{it.id}
    val children=notes.groupBy{note->note.parentPageId?.takeIf(byId::containsKey)}
    fun ordered(parent:String?)=children[parent].orEmpty().sortedWith(compareBy<NoteSummary>{it.sortOrder}.thenBy{it.title})
    val result=mutableListOf<VisibleNoteTreeRow>();val visiting=mutableSetOf<String>()
    fun visit(parent:String?,depth:Int){ordered(parent).forEach{note->
        if(!visiting.add(note.id))return@forEach
        val hasChildren=children[note.id].orEmpty().isNotEmpty()
        result+=VisibleNoteTreeRow(note,depth,hasChildren)
        if(hasChildren&&expanded[note.id]!=false)visit(note.id,depth+1)
        visiting-=note.id
    }}
    visit(null,0);return result
}

@Composable internal fun MovePageDialog(page:NoteSummary,notes:List<NoteSummary>,onDismiss:()->Unit,onMove:(String?)->Unit){
    var query by rememberSaveable{mutableStateOf("")}
    val index=remember(notes){NoteHierarchyIndex(notes)}
    val descendants=remember(page.id,index){index.descendants(page.id)+page.id}
    val targets=remember(notes,query,descendants,index){notes.filter{it.itemType=="note"&&it.deletedAt==null&&it.id !in descendants&&(query.isBlank()||query.trim().split(Regex("\\s+")).all{term->index.path(it.id).contains(term,true)})}.sortedWith(compareBy<NoteSummary>{it.folderName}.thenBy{it.title}).take(200)}
    AlertDialog(onDismissRequest=onDismiss,title={Text("移动页面")},text={Column(Modifier.fillMaxWidth().heightIn(max=540.dp)){OutlinedTextField(query,{query=it},Modifier.fillMaxWidth(),singleLine=true,label={Text("搜索目标页面")});LazyColumn(Modifier.fillMaxWidth().weight(1f,false)){item{ListItem(headlineContent={Text("当前分区的顶层")},leadingContent={Icon(Icons.Default.Home,null)},modifier=Modifier.clickable{onMove(null)})};items(targets,key={it.id}){target->ListItem(headlineContent={Text(target.title.ifBlank{"无标题"})},supportingContent={Text(index.path(target.id,false),maxLines=2)},leadingContent={Icon(Icons.Default.Description,null)},modifier=Modifier.clickable{onMove(target.id)}.testTag("move-target-${target.id}"))}}}},confirmButton={},dismissButton={TextButton(onDismiss){Text("取消")}})
}

@Composable private fun Editor(original:NoteEntity,repo:SyncRepository,surface:EditorSurfaceState,initiallyEditing:Boolean,encryptedUnlocked:Boolean,initialSearchQuery:String?=null,onOpenNote:(String)->Unit,onBack:()->Unit,onBackProgress:(Float)->Unit={},onNewChild:(NoteEntity)->Unit={},onEditModeChanged:(Boolean)->Unit={},onOpenAiForNote:(NoteEntity)->Unit={}){EditorPane(original,repo,surface,showBack=true,initiallyEditing=initiallyEditing,encryptedUnlocked=encryptedUnlocked,initialSearchQuery=initialSearchQuery,onOpenNote=onOpenNote,onBackProgress=onBackProgress,onNewChild=onNewChild,onEditModeChanged=onEditModeChanged,onOpenAiForNote=onOpenAiForNote,onDone={onBack()})}

@OptIn(ExperimentalMaterial3Api::class,ExperimentalLayoutApi::class)
@Composable private fun EditorPane(original:NoteEntity,repo:SyncRepository,surface:EditorSurfaceState,showBack:Boolean=false,initiallyEditing:Boolean=false,encryptedUnlocked:Boolean=false,initialSearchQuery:String?=null,onOpenNote:(String)->Unit={},onBackProgress:(Float)->Unit={},onNewChild:(NoteEntity)->Unit={},onEditModeChanged:(Boolean)->Unit={},onOpenAiForNote:(NoteEntity)->Unit={},onDone:(NoteEntity)->Unit){
    var n by remember(original.id,original.version){mutableStateOf(original)}
    val latestDraft=remember(original.id,original.version){mutableStateOf(original)}
    var caretStart by surface.caretStart
    var caretEnd by surface.caretEnd
    var bodyValue by remember(original.id,original.version){mutableStateOf(TextFieldValue(original.body,TextRange(caretStart.coerceIn(0,original.body.length),caretEnd.coerceIn(0,original.body.length))))}
    LaunchedEffect(bodyValue.selection){caretStart=bodyValue.selection.start;caretEnd=bodyValue.selection.end}
    val undoHistory=remember(original.id){EditorUndoHistory()}
    var historyTick by remember{mutableIntStateOf(0)}
    var moreMenu by remember{mutableStateOf(false)}
    var tagsSheet by remember{mutableStateOf(false)}
    var exportSheet by rememberSaveable{mutableStateOf(false)}
    var libraryMove by remember{mutableStateOf(false)}
    var pageMove by remember{mutableStateOf(false)}
    var editorOutline by remember{mutableStateOf(false)}
    var permanentConfirm by remember{mutableStateOf(false)}
    var privateAiNotice by remember{mutableStateOf(false)}
    var editorMessage by remember{mutableStateOf<String?>(null)}
    var editorNotice by remember{mutableStateOf<String?>(null)}
    var readerAction by remember{mutableStateOf<String?>(null)}
    var showHierarchy by rememberSaveable{mutableStateOf(false)}
    // Outline headings only; parsed off the main thread after typing pauses.
    var editorDocument by remember(original.id){mutableStateOf<ParsedMarkdownDocument?>(null)}
    LaunchedEffect(n.body){delay(300);editorDocument=withContext(Dispatchers.Default){MarkdownDocumentParser.parse(n.body)}}
    val attachments by repo.assets(n.id).collectAsState(initial=emptyList());val scope=rememberCoroutineScope()
    val allNotes by repo.notes.collectAsState(initial=emptyList())
    // Derived once per library change, not on every keystroke.
    val hierarchyNotes=remember(allNotes,encryptedUnlocked){allNotes.filter{canExposeNote(it,encryptedUnlocked,repo::isEncrypted)}}
    val linkTitles=remember(hierarchyNotes){hierarchyNotes.associate{it.id to it.title}}
    val saveError by repo.saveError.collectAsState()
    val saveStates by repo.noteSaveStates.collectAsState();val saveState=saveStates[n.id]
    val context=LocalContext.current;val lifecycleOwner=LocalLifecycleOwner.current
    val voiceState by VoiceRecorder.state.collectAsState()
    val recording=voiceState.isActive&&voiceState.noteId==n.id
    val editorFocus=androidx.compose.ui.platform.LocalFocusManager.current
    val folders by repo.folders.collectAsState(initial=emptyList());val tags by repo.tags.collectAsState(initial=emptyList());var folderMenu by remember{mutableStateOf(false)};var parentMenu by remember{mutableStateOf(false)}
    val steps by repo.steps(n.id).collectAsState(initial=emptyList())
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.GetContent()){uri->uri?.let{source->scope.launch{
        runCatching{repo.flushDraft(latestDraft.value).join();check(repo.noteSaveStates.value[n.id]!=NoteSaveState.Failed){"请先保存笔记"};repo.attach(n.id,source)}.onSuccess{asset->
            if(asset.kind=="image"){
                val syntax="\n\n${NotebookAssetSyntax.imageMarkdown(asset.id,asset.filename)}\n\n"
                val start=bodyValue.selection.min
                val end=bodyValue.selection.max
                val next=bodyValue.text.substring(0,start)+syntax+bodyValue.text.substring(end)
                undoHistory.record(EditorSnapshot(n.title,bodyValue));historyTick++
                bodyValue=TextFieldValue(next,TextRange(start+syntax.length))
                val updated=n.copy(body=next)
                latestDraft.value=updated
                n=updated
                repo.queueDraft(updated)
            }
        }.onFailure{editorMessage="添加附件失败：${it.localizedMessage}"}
    }}}
    fun startVoiceForNote(){
        scope.launch{
            runCatching{
                repo.flushDraft(latestDraft.value).join()
                check(repo.noteSaveStates.value[n.id]!=NoteSaveState.Failed){"请先保存笔记"}
                val tagNames=tags.filter{it.id in n.tagIds.split(',')}.map{it.name}
                val recentTitles=allNotes.filter{it.deletedAt==null&&!repo.isEncrypted(it)}.take(15).map{it.title}
                val folderLabel=folders.firstOrNull{it.id==n.folderId}?.name?:n.folderName
                val hotwords=VoiceAudioFormatters.extractHotwords(n.title,folderLabel,tagNames,recentTitles)
                VoiceRecorder.start(context,latestDraft.value,hotwords=hotwords,startExpanded=false)
            }.onFailure{editorMessage="无法开始录音：${it.localizedMessage}"}
        }
    }
    val microphonePermission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()){granted->
        if(granted)startVoiceForNote()
        else editorMessage="未获得麦克风权限，录音未开始"
    }
    fun toggleVoiceRecording(){
        if(recording)VoiceRecorder.stop()
        else{
            val hasPerm=ContextCompat.checkSelfPermission(context,Manifest.permission.RECORD_AUDIO)==android.content.pm.PackageManager.PERMISSION_GRANTED||VoiceRecorder.testPcmSourceOverride!=null
            if(hasPerm)startVoiceForNote() else microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    fun notificationsGranted()=android.os.Build.VERSION.SDK_INT<33||context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)==android.content.pm.PackageManager.PERMISSION_GRANTED
    var notificationsAllowed by remember{mutableStateOf(notificationsGranted())}
    val notificationPermission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()){notificationsAllowed=notificationsGranted()}
    fun requestNotifications(){if(android.os.Build.VERSION.SDK_INT>=33)notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)}

    var reminderDialog by remember{mutableStateOf(false)};var deleteDialog by remember{mutableStateOf(false)};var historyDialog by remember{mutableStateOf(false)};var historyRevisions by remember(original.id){mutableStateOf<List<NoteRevisionSummary>>(emptyList())};var showSavedCheck by remember(original.id){mutableStateOf(false)}
    var referencePicker by remember(original.id){mutableStateOf(false)}
    var editMode by remember(original.id){mutableStateOf(initiallyEditing&&original.itemType!="todo")}
    LaunchedEffect(editMode){onEditModeChanged(editMode)}
    val initialEditableKey=remember(original.id,original.version){editableKey(original)}
    LaunchedEffect(saveState){if(saveState==NoteSaveState.Saved){showSavedCheck=true;delay(600);showSavedCheck=false;repo.acknowledgeSaved(n.id)}else showSavedCheck=false}
    fun updateNote(next:NoteEntity){latestDraft.value=next;n=next;repo.queueDraft(next)}
    fun changeBody(next:TextFieldValue,typing:Boolean=false){
        if(next.text!=bodyValue.text){undoHistory.record(EditorSnapshot(n.title,bodyValue),typing);historyTick++}
        bodyValue=next
        if(next.text!=n.body)updateNote(n.copy(body=next.text))
    }
    fun changeTitle(next:String){if(next!=n.title){undoHistory.record(EditorSnapshot(n.title,bodyValue),true,field="title");historyTick++;VoiceRecorder.updateNoteTitleIfRecording(n.id,next);updateNote(n.copy(title=next))}}
    fun restoreEditor(snapshot:EditorSnapshot?){snapshot?.let{bodyValue=it.value;updateNote(n.copy(title=it.title,body=it.value.text));historyTick++}}
    val liveVoiceToken=remember(n.id){Any()}
    val handleLiveVoiceSegment by rememberUpdatedState<(TranscriptCommitEvent)->Unit>{ev->
        val cur=bodyValue.text
        val nextText=VoiceAudioFormatters.appendSegmentToNoteBody(cur,ev.text,ev.startMs,ev.includeTimestamps,ev.startNewParagraph)
        if(nextText!=cur){
            val cursorAtEnd=bodyValue.selection.max>=cur.length
            val nextSel=if(cursorAtEnd)TextRange(nextText.length)else TextRange(bodyValue.selection.start.coerceIn(0,nextText.length),bodyValue.selection.end.coerceIn(0,nextText.length))
            changeBody(TextFieldValue(nextText,nextSel),typing=false)
        }
    }
    DisposableEffect(n.id){
        VoiceRecorder.registerLiveEditor(liveVoiceToken,n.id){handleLiveVoiceSegment(it)}
        onDispose{VoiceRecorder.unregisterLiveEditor(liveVoiceToken)}
    }
    val editorKeyboard=androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    fun finishEditing(){scope.launch{
        withContext(Dispatchers.Main.immediate){editorKeyboard?.hide()}
        val activelyRecording=VoiceRecorder.state.value.let{it.isActive&&it.noteId==n.id}
        if(!activelyRecording&&n.title.isBlank()&&n.body.isBlank()&&attachments.isEmpty()&&steps.isEmpty()&&!repo.hasStoredNote(n.id)){repo.discardUnsavedMarker(n.id);onDone(n);return@launch}
        repo.flushDraft(latestDraft.value).join();if(repo.noteSaveStates.value[n.id]!=NoteSaveState.Failed)editMode=false
    }}
    DisposableEffect(lifecycleOwner,original.id,original.version){
        val observer=LifecycleEventObserver{_,event->
            val latest=latestDraft.value
            if(event==Lifecycle.Event.ON_RESUME)notificationsAllowed=notificationsGranted()
            if(event==Lifecycle.Event.ON_STOP){if(editableKey(latest)!=initialEditableKey)repo.flushDraft(latest)}
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose{
            lifecycleOwner.lifecycle.removeObserver(observer)
            val latest=latestDraft.value
            // Closing or switching notes is the natural moment to upload.
            repo.closeNote(latest.takeIf{editableKey(it)!=initialEditableKey})
        }
    }
    var leaving by remember(original.id){mutableStateOf(false)}
    fun flushLatestAndFinish(){
        if(leaving)return
        leaving=true
        scope.launch{
            val latest=latestDraft.value
            if(latest.itemType=="todo"&&latest.title.isBlank()&&latest.body.isBlank()&&steps.isEmpty()&&attachments.isEmpty()&&!repo.hasStoredNote(latest.id)){repo.discardUnsavedMarker(latest.id);onDone(latest);return@launch}
            repo.flushDraft(latest).join()
            if(repo.noteSaveStates.value[latest.id]==NoteSaveState.Failed){leaving=false;return@launch}
            onDone(latest)
        }
    }
    BackHandler{if(editMode)finishEditing()else flushLatestAndFinish()}
    androidx.activity.compose.PredictiveBackHandler(enabled=showBack&&!editMode){events->
        try{events.collect{onBackProgress(it.progress)};flushLatestAndFinish()}
        catch(cancelled:kotlinx.coroutines.CancellationException){onBackProgress(0f);throw cancelled}
    }
    // A note with no body but sub-notes opens as a list of them instead of a blank page.
    val emptyParent=remember(hierarchyNotes,n.id,n.itemType,n.deletedAt,n.body.isBlank()){
        if(n.itemType=="note"&&n.deletedAt==null&&n.body.isBlank()){
            val index=NoteHierarchyIndex(hierarchyNotes)
            index.children[n.id].orEmpty().takeIf{it.isNotEmpty()}?.let{kids->kids to index.children.mapNotNull{(parent,list)->parent?.let{it to list.size}}.toMap()}
        }else null
    }
    Column(Modifier.fillMaxSize().background(notePageBackground()).statusBarsPadding().navigationBarsPadding()){
        saveError?.let{Text(it,Modifier.padding(16.dp).clickable{repo.clearSaveError()},color=MaterialTheme.colorScheme.error)}
        editorMessage?.let{Text(it,Modifier.padding(16.dp).clickable{editorMessage=null},color=MaterialTheme.colorScheme.error)}
        editorNotice?.let{Text(it,Modifier.padding(horizontal=16.dp,vertical=8.dp).clickable{editorNotice=null},color=MaterialTheme.colorScheme.primary,fontSize=13.sp)}
        LaunchedEffect(editorNotice){if(editorNotice!=null){delay(2_200);editorNotice=null}}
        if(n.conflict){Surface(color=MaterialTheme.colorScheme.errorContainer){Column(Modifier.padding(12.dp)){Text("此项目在本机和服务器上都被修改");Row{TextButton({scope.launch{repo.keepLocal(n.id);repo.loadNote(n.id)?.let{updateNote(it)}}}){Text("保留本机")};TextButton({scope.launch{repo.acceptRemote(n.id);repo.loadNote(n.id)?.let{latestDraft.value=it;n=it;bodyValue=TextFieldValue(it.body)}}}){Text("采用服务器版本")}}}}}
        val triggerNoteAi:()->Unit={
            scope.launch{
                repo.flushDraft(latestDraft.value).join()
                if(repo.isEncrypted(latestDraft.value)){
                    privateAiNotice=true
                }else{
                    onOpenAiForNote(latestDraft.value)
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(start=12.dp,end=12.dp,top=0.dp,bottom=4.dp),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){
            if(showBack)RoundTool(Icons.Default.ArrowBack,"返回",{if(editMode)finishEditing()else flushLatestAndFinish()},enabled=!leaving)
            if(editMode){
                RoundTool(Icons.Default.Toc,"目录",{editorOutline=true})
                Spacer(Modifier.width(24.dp))
                val tick=historyTick
                RoundTool(Icons.Default.Undo,"撤销",{restoreEditor(undoHistory.undo(EditorSnapshot(n.title,bodyValue)))},enabled=undoHistory.canUndo&&tick>=0)
                RoundTool(Icons.Default.Redo,"重做",{restoreEditor(undoHistory.redo(EditorSnapshot(n.title,bodyValue)))},enabled=undoHistory.canRedo&&tick>=0)
                Spacer(Modifier.weight(1f))
                // Saving is continuous and local; only a failure needs attention.
                if(saveState==NoteSaveState.Failed)SaveStatusAction(saveState,showSavedCheck){repo.flushDraft(latestDraft.value)}
                TextButton({finishEditing()},Modifier.testTag("preview-mode").semantics{contentDescription="完成"},shape=androidx.compose.foundation.shape.CircleShape,colors=ButtonDefaults.textButtonColors(containerColor=MaterialTheme.colorScheme.surface,contentColor=MaterialTheme.colorScheme.onSurface)){Text("完成")}
            }else{
                if(n.deletedAt!=null)Text("最近删除",Modifier.weight(1f).padding(start=8.dp),fontSize=12.sp,color=MaterialTheme.colorScheme.onSurfaceVariant)else Spacer(Modifier.weight(1f))
                // Editing sits with the other tools instead of a large bar over the text.
                if(n.deletedAt==null&&n.itemType!="todo")TextButton({editMode=true;bodyValue=TextFieldValue(n.body,TextRange(n.body.length))},Modifier.testTag("edit-mode"),shape=androidx.compose.foundation.shape.CircleShape,colors=ButtonDefaults.textButtonColors(containerColor=MaterialTheme.colorScheme.surface,contentColor=MaterialTheme.colorScheme.onSurface),contentPadding=PaddingValues(horizontal=14.dp)){Icon(Icons.Default.Edit,null,Modifier.size(18.dp));Spacer(Modifier.width(6.dp));Text("编辑")}
                if(n.deletedAt==null&&n.itemType!="todo")RoundTool(Icons.Default.AutoAwesome,"AI 解读",triggerNoteAi,modifier=Modifier.testTag("note-ai"))
                if(n.itemType!="todo")RoundTool(Icons.Default.Toc,"目录",{readerAction="outline"})
                RoundTool(Icons.Default.IosShare,"分享与导出",{exportSheet=true})
                Box{RoundTool(Icons.Default.MoreVert,"笔记更多",{moreMenu=true});DropdownMenu(moreMenu,{moreMenu=false}){
                    if(n.itemType!="todo"){
                        if(n.deletedAt==null)DropdownMenuItem({Text(if(recording)"停止语音录制" else "边录边转文字")},{moreMenu=false;toggleVoiceRecording()},leadingIcon={Icon(if(recording)Icons.Default.Stop else Icons.Default.Mic,null)})
                        DropdownMenuItem({Text("AI 解读与提问")},{moreMenu=false;triggerNoteAi()},leadingIcon={Icon(Icons.Default.AutoAwesome,null)})
                        DropdownMenuItem({Text("朗读全文")},{moreMenu=false;readerAction="speak"},leadingIcon={Icon(Icons.Default.RecordVoiceOver,null)})
                        DropdownMenuItem({Text("文档内查找")},{moreMenu=false;readerAction="find"})
                        DropdownMenuItem({Text("反向链接")},{moreMenu=false;readerAction="backlinks"},leadingIcon={Icon(Icons.Default.Link,null)})
                        DropdownMenuItem({Text("阅读设置")},{moreMenu=false;readerAction="settings"},leadingIcon={Icon(Icons.Default.TextFields,null)})
                    }
                    DropdownMenuItem({Text("保存历史快照")},{moreMenu=false;scope.launch{repo.flushDraft(latestDraft.value).join();runCatching{repo.createManualSnapshot(n.id)}.onSuccess{editorNotice="已创建当前版本历史快照"}.onFailure{editorMessage=it.localizedMessage}}},leadingIcon={Icon(Icons.Default.BookmarkAdded,null)})
                    DropdownMenuItem({Text("版本历史")},{moreMenu=false;scope.launch{repo.flushDraft(n).join();historyRevisions=repo.revisions(n.id);historyDialog=true}},leadingIcon={Icon(Icons.Default.History,"版本历史")})
                    if(n.deletedAt==null){
                        if(!repo.isEncrypted(n))DropdownMenuItem({Text("标签")},{moreMenu=false;tagsSheet=true})
                        DropdownMenuItem({Text(if(n.itemType=="todo")"移到其他列表" else "笔记库与上级页面")},{moreMenu=false;folderMenu=true})
                        if(n.itemType=="note")DropdownMenuItem({Text("新建子页面")},{moreMenu=false;scope.launch{repo.flushDraft(n).join();onNewChild(n)}})
                        DropdownMenuItem({Text("创建副本")},{moreMenu=false;scope.launch{runCatching{repo.duplicateNote(n.id)}.onSuccess{onOpenNote(it.id)}.onFailure{editorMessage=it.localizedMessage}}})
                        DropdownMenuItem({Text(if(n.itemType=="todo")"删除待办" else "删除笔记")},{moreMenu=false;deleteDialog=true},modifier=Modifier.testTag("delete-item"),leadingIcon={Icon(Icons.Default.DeleteOutline,null)})
                    }
                }}
            }
        }
        if(n.itemType=="note"&&n.deletedAt==null)NoteBreadcrumb(n,hierarchyNotes,{onOpenNote(it)},{editorKeyboard?.hide();editorFocus.clearFocus();scope.launch{repo.flushDraft(latestDraft.value).join();if(repo.noteSaveStates.value[n.id]!=NoteSaveState.Failed){showHierarchy=true}}})
        if(!editMode){
            if(n.itemType=="todo")TodoDetail(
                note=n,steps=steps,attachments=attachments,
                libraryName=folders.firstOrNull{it.id==n.folderId}?.name?:n.folderName.ifBlank{"未分类"},
                notificationsAllowed=notificationsAllowed,
                onChange=::updateNote,
                onSaveSteps={list->repo.saveStepsAsync(n.id,list,latestDraft.value)},
                onPickLibrary={folderMenu=true},
                onRequestNotifications=::requestNotifications,
                onOpenNotificationSettings={runCatching{context.startActivity(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(android.provider.Settings.EXTRA_APP_PACKAGE,context.packageName))}},
                modifier=Modifier.fillMaxWidth().weight(1f),
            )else if(emptyParent!=null)ChildNotesOverview(n.title,n.icon,emptyParent.first,emptyParent.second,onOpenNote,{editMode=true;bodyValue=TextFieldValue(n.body,TextRange(n.body.length))},Modifier.fillMaxWidth().weight(1f).padding(horizontal=24.dp))else ReadingPane(n,repo,steps,attachments,encryptedUnlocked,onOpenNote,Modifier.fillMaxWidth().weight(1f).padding(horizontal=24.dp).testTag("markdown-view"),onUpdateBody={changeBody(TextFieldValue(it))},readerAction=readerAction,onActionConsumed={readerAction=null},onTags={tagsSheet=true},onTable={from,to->surface.tableStart.intValue=from;surface.tableEnd.intValue=to},initialSearchQuery=initialSearchQuery)
            if(n.deletedAt!=null)FloatingPill(Modifier.align(androidx.compose.ui.Alignment.CenterHorizontally).padding(horizontal=24.dp,vertical=16.dp)){
                run {TextButton({scope.launch{runCatching{repo.restore(n.id);repo.loadNote(n.id)?.let{latestDraft.value=it;n=it}}.onFailure{editorMessage=it.localizedMessage}}}){Text("恢复")};TextButton({permanentConfirm=true}){Text("彻底删除",color=MaterialTheme.colorScheme.error)}}
            }
        }else Box(Modifier.weight(1f)){
            val bottomHistoryTick=historyTick
            ReferenceEditorBody(n.title,::changeTitle,bodyValue,{changeBody(it,true)},{referencePicker=true},{picker.launch("image/*")},{picker.launch("*/*")},{toggleVoiceRecording()},recording,surface=surface,onTable={from,to->surface.tableStart.intValue=from;surface.tableEnd.intValue=to},onCommand={changeBody(it,false)},assets=attachments,timestamp=java.text.SimpleDateFormat("yyyy/M/d HH:mm",Locale.CHINA).format(Date(n.createdAt)),afterTitle={if(!repo.isEncrypted(n))ReferenceMetaChip(if(n.tagIds.isBlank())"添加标签" else "标签",Icons.Default.Add){tagsSheet=true}},titles=linkTitles,onCaret={at->bodyValue=bodyValue.copy(selection=TextRange(at.coerceIn(0,bodyValue.text.length)),composition=null)},canUndo=undoHistory.canUndo&&bottomHistoryTick>=0,canRedo=undoHistory.canRedo&&bottomHistoryTick>=0,onUndo={restoreEditor(undoHistory.undo(EditorSnapshot(n.title,bodyValue)))},onRedo={restoreEditor(undoHistory.redo(EditorSnapshot(n.title,bodyValue)))}){
                attachments.filter{it.id !in NotebookAssetSyntax.images(n.body).map{image->image.assetId}}.forEach{AttachmentView(it)}
                FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                    ReferenceMetaChip(folders.firstOrNull{it.id==n.folderId}?.name?:n.folderName,Icons.Default.Folder){folderMenu=true}

                    // New reminders belong to todos; a note keeps showing one it already has so it can be changed or cleared.
                    n.reminderAt?.let{at->ReferenceMetaChip("提醒 "+scheduleLabel(at,System.currentTimeMillis(),allDay=false),Icons.Default.NotificationsNone){reminderDialog=true}}
                }

            }
        }
    }
    if(showHierarchy)ReferenceHierarchySheet(hierarchyNotes,folders,repo,currentId=n.id,onDismiss={showHierarchy=false},onOpen=onOpenNote,onCreateChild={id->scope.launch{repo.flushDraft(latestDraft.value).join();repo.loadNote(id)?.let(onNewChild)}},onMoved={scope.launch{repo.loadNote(n.id)?.let{moved->val updated=n.copy(folderId=moved.folderId,folderName=moved.folderName,parentPageId=moved.parentPageId,sortOrder=moved.sortOrder,treeUpdatedAt=moved.treeUpdatedAt);latestDraft.value=updated;n=updated}}},onStatus={editorMessage=it})
    val tableFrom=surface.tableStart.intValue
    val tableTo=surface.tableEnd.intValue
    if(tableFrom>=0&&tableTo in tableFrom..n.body.length)TableEditorDialog(n.body.substring(tableFrom,tableTo),n.deletedAt!=null,{surface.tableStart.intValue=-1}){markdown->
        surface.tableStart.intValue=-1
        changeBody(TextFieldValue(n.body.replaceRange(tableFrom,tableTo,markdown),TextRange(tableFrom+markdown.length)),false)
    }
    if(folderMenu)ModalBottomSheet(onDismissRequest={folderMenu=false}){
        SheetTitle("笔记库与上级页面",{folderMenu=false})
        val encrypted=repo.isEncrypted(n)
        if(!encrypted)ListItem(headlineContent={Text("未分类")},modifier=Modifier.clickable{updateNote(n.copy(folderId=null,folderName="未分类",parentPageId=null,treeUpdatedAt=maxOf(System.currentTimeMillis(),n.treeUpdatedAt.coerceAtMost(Long.MAX_VALUE-1)+1)));folderMenu=false})
        LazyColumn(Modifier.heightIn(max=320.dp)){items(folders.filter{it.type==if(encrypted)"encryptedFolder" else if(n.itemType=="todo")"todoList" else "noteFolder"},key={it.id}){folder->ListItem(headlineContent={Text(folder.name)},leadingContent={LibraryCover(libraryColor(folder.color),Modifier.size(44.dp,38.dp),encrypted)},modifier=Modifier.clickable{if(encrypted)repo.moveEncrypted(n.id,folder.id);updateNote(n.copy(folderId=folder.id,folderName=folder.name,parentPageId=null,treeUpdatedAt=maxOf(System.currentTimeMillis(),n.treeUpdatedAt.coerceAtMost(Long.MAX_VALUE-1)+1)));folderMenu=false})}}
        if(n.itemType=="note")TextButton({folderMenu=false;pageMove=true}){Icon(Icons.Default.AccountTree,null);Text("移动到上级页面…")};Spacer(Modifier.height(24.dp))
    }
    if(pageMove)allNotes.firstOrNull{it.id==n.id}?.let{summary->MovePageDialog(summary,allNotes.filter{repo.isEncrypted(it)==repo.isEncrypted(n)},{pageMove=false}){parent->pageMove=false;scope.launch{repo.flushDraft(n).join();runCatching{repo.movePage(n.id,parent)}.onSuccess{latestDraft.value=it;n=it}.onFailure{editorMessage=it.localizedMessage}}}}
    if(tagsSheet)NoteTagsSheet(tags,n.tagIds,{tagsSheet=false},{updateNote(n.copy(tagIds=it))}){name->scope.launch{val id=UUID.randomUUID().toString();repo.saveTag(name,id=id);updateNote(n.copy(tagIds=(n.tagIds.split(',').filter(String::isNotBlank)+id).joinToString(",")))}}
    if(exportSheet)ExportSheet(n,{exportSheet=false}){repo.flushDraft(latestDraft.value).join();check(repo.noteSaveStates.value[n.id]!=NoteSaveState.Failed){"请先重试保存笔记"}}
    if(editorOutline)ModalBottomSheet(onDismissRequest={editorOutline=false}){SheetTitle("目录",{editorOutline=false});val headings=editorDocument?.headings.orEmpty();if(headings.isEmpty())Text("添加标题后，这里会出现目录",Modifier.padding(24.dp),color=MaterialTheme.colorScheme.onSurfaceVariant)else{val active=activeHeadingIndex(headings,bodyValue.selection.start);val listState=rememberLazyListState(maxOf(0,active-2));LazyColumn(Modifier.heightIn(max=440.dp),listState){itemsIndexed(headings,key={_,h->h.blockId}){index,heading->OutlineRow(heading.title,heading.level,index==active,1){bodyValue=bodyValue.copy(selection=TextRange(heading.sourceOffsetUtf16));editorOutline=false}}}};Spacer(Modifier.height(24.dp))}
    if(permanentConfirm)AlertDialog(onDismissRequest={permanentConfirm=false},title={Text("彻底删除笔记？")},text={Text("此操作无法恢复。")},confirmButton={Button({permanentConfirm=false;if(recording)VoiceRecorder.cancelAndDiscard();scope.launch{runCatching{repo.deletePermanently(n.id)}.onSuccess{onDone(n)}.onFailure{editorMessage="彻底删除失败：${it.localizedMessage?:"请重试"}"}}},colors=ButtonDefaults.buttonColors(containerColor=MaterialTheme.colorScheme.error)){Text("彻底删除")}},dismissButton={TextButton({permanentConfirm=false}){Text("取消")}})
    if(referencePicker)ReferencePickerDialog(
        notes=visibleReferenceNotes(allNotes,n.id,encryptedUnlocked,repo::isEncrypted),
        onDismiss={referencePicker=false},
        onSelect={target,embed->
            val syntax="${if(embed)"!" else ""}[[page:${target.id}]]"
            val start=bodyValue.selection.min
            val end=bodyValue.selection.max
            val next=bodyValue.text.substring(0,start)+syntax+bodyValue.text.substring(end)
            changeBody(TextFieldValue(next,TextRange(start+syntax.length)))
            referencePicker=false
        }
    )
    if(privateAiNotice)AlertDialog(
        onDismissRequest={privateAiNotice=false},
        icon={Icon(Icons.Default.Security,null)},
        title={Text("私密内容保护")},
        text={Text("为保障数据安全，私密文件夹中的笔记不会发送给外部 AI 服务（${repo.aiSettings().provider.label}）。")},
        confirmButton={TextButton({privateAiNotice=false}){Text("知道了")}},
    )
    if(historyDialog)RevisionHistoryDialog(
        revisions=historyRevisions,
        onDismiss={historyDialog=false},
        onCreateSnapshot={
            scope.launch{
                repo.flushDraft(latestDraft.value).join()
                runCatching{repo.createManualSnapshot(n.id)}.onSuccess{
                    historyRevisions=repo.revisions(n.id)
                    editorNotice="已保存当前内容快照"
                }.onFailure{editorMessage=it.localizedMessage}
            }
        },
        onRestore={revision->
            scope.launch{
                runCatching{repo.restoreRevision(n.id,revision.id)}.onSuccess{restored->
                    latestDraft.value=restored
                    n=restored
                    bodyValue=TextFieldValue(restored.body)
                    editMode=false
                    historyDialog=false
                    editorNotice="已恢复历史版本（恢复前内容已自动存为快照）"
                }
            }
        }
    )
    if(reminderDialog)ScheduleDialog("提醒",n.reminderAt,System.currentTimeMillis()+3_600_000,allowAllDay=false,repeat=n.recurrence,onDismiss={reminderDialog=false}){at,rule->updateNote(n.copy(reminderAt=at,recurrence=rule?:"none"));if(!notificationsAllowed)requestNotifications();reminderDialog=false}
    if(deleteDialog){val itemLabel=if(n.itemType=="todo")"计划" else "笔记";val hasChildren=allNotes.any{it.parentPageId==n.id};AlertDialog(onDismissRequest={deleteDialog=false},icon={Icon(Icons.Default.Delete,null,tint=MaterialTheme.colorScheme.error)},title={Text("删除$itemLabel？")},text={Text(if(hasChildren)"此页面及全部子页面会一起移入回收站，可以稍后恢复。" else "删除后会移入回收站，可以稍后恢复。")},confirmButton={Button({deleteDialog=false;if(recording)VoiceRecorder.cancelAndDiscard();scope.launch{repo.flushDraft(n).join();repo.moveToTrash(n.id);onDone(n.copy(deletedAt=System.currentTimeMillis()))}},colors=ButtonDefaults.buttonColors(containerColor=MaterialTheme.colorScheme.error)){Text("删除")}},dismissButton={TextButton({deleteDialog=false}){Text("取消")}})}
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun RevisionHistoryDialog(revisions:List<NoteRevisionSummary>,onDismiss:()->Unit,onCreateSnapshot:()->Unit={},onRestore:(NoteRevisionSummary)->Unit){
    var selected by remember(revisions){mutableStateOf<NoteRevisionSummary?>(null)}
    var confirmRestore by remember{mutableStateOf(false)}
    ModalBottomSheet(onDismissRequest=onDismiss){
        Column(Modifier.fillMaxWidth().fillMaxHeight(.9f).padding(horizontal=20.dp)){
            Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){
                Text("版本历史",style=MaterialTheme.typography.titleLarge)
                Spacer(Modifier.weight(1f))
                if(selected==null){
                    OutlinedButton(onCreateSnapshot){
                        Icon(Icons.Default.BookmarkAdded,null,Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("创建快照")
                    }
                }else{
                    Button({confirmRestore=true}){Text("恢复此版本")}
                }
            }
            when {
                selected==null -> {
                    val items=revisions
                    if(items.isEmpty())Box(Modifier.fillMaxSize(),contentAlignment=androidx.compose.ui.Alignment.Center){Text("还没有可恢复的历史版本，可点击右上角创建快照",color=MaterialTheme.colorScheme.onSurfaceVariant)}
                    else LazyColumn(Modifier.fillMaxSize()){items(items,key={it.id}){revision->ListItem(headlineContent={Text(DateFormat.getDateTimeInstance(DateFormat.MEDIUM,DateFormat.SHORT).format(Date(revision.createdAt)))},supportingContent={Text(when(revision.reason){"manual"->"手动快照 / 恢复前备份";"import"->"同步或导入";else->"自动保存"})},leadingContent={Icon(Icons.Default.Restore,null)},modifier=Modifier.testTag("history-revision-${revision.id}").clickable{selected=revision})}}
                }
                else -> Column(Modifier.fillMaxSize()){TextButton({selected=null}){Icon(Icons.Default.ArrowBack,null);Text("返回版本列表")};MarkdownView(selected!!.markdown,Modifier.fillMaxWidth().weight(1f).testTag("history-preview").verticalScroll(androidx.compose.foundation.rememberScrollState()))}
            }
        }
    }
    if(confirmRestore)AlertDialog(onDismissRequest={confirmRestore=false},title={Text("恢复这个版本？")},text={Text("恢复前会自动将当前正文保存为一条快照，你可以随时撤销恢复。")},confirmButton={Button({confirmRestore=false;selected?.let(onRestore)}){Text("恢复")}},dismissButton={TextButton({confirmRestore=false}){Text("取消")}})
}

@Composable private fun ReferencePickerDialog(notes:List<NoteSummary>,onDismiss:()->Unit,onSelect:(NoteSummary,Boolean)->Unit){
    var query by rememberSaveable{mutableStateOf("")}
    var embed by remember{mutableStateOf(false)}
    val visible=remember(notes,query){notes.filter{query.isBlank()||it.title.contains(query,true)||it.preview.contains(query,true)}.take(100)}
    AlertDialog(
        onDismissRequest=onDismiss,
        title={Text("插入双链")},
        text={Column(Modifier.fillMaxWidth().heightIn(max=520.dp)){
            OutlinedTextField(query,{query=it},Modifier.fillMaxWidth(),singleLine=true,label={Text("搜索页面标题或内容")})
            Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){Switch(embed,{embed=it});Text(if(embed)"嵌入整篇内容" else "只显示页面链接",Modifier.padding(start=8.dp))}
            LazyColumn(Modifier.fillMaxWidth().weight(1f,false)){items(visible,key={it.id}){target->ListItem(headlineContent={Text(target.title.ifBlank{"无标题"},maxLines=1)},supportingContent={Text(target.preview,maxLines=2)},leadingContent={Icon(Icons.Default.Description,null)},modifier=Modifier.clickable{onSelect(target,embed)})}}
        }},
        confirmButton={},
        dismissButton={TextButton(onDismiss){Text("取消")}}
    )
}

private fun editableKey(n:NoteEntity)=listOf<Any?>(n.title,n.body,n.folderId,n.folderName,n.icon,n.parentPageId,n.sortOrder,n.treeUpdatedAt,n.reminderAt,n.recurrence,n.tagIds,n.deletedAt,n.itemType,n.dueAt,n.completedAt,n.important,n.viewMode)

@Composable private fun SaveStatusAction(state:NoteSaveState?,showSavedCheck:Boolean,onSave:()->Unit){
    when(state){
        NoteSaveState.Pending->IconButton(onSave,modifier=Modifier.testTag("save-status")){Icon(Icons.Default.Save,"保存",tint=MaterialTheme.colorScheme.primary)}
        NoteSaveState.Saving->Box(Modifier.size(48.dp).testTag("save-status"),contentAlignment=androidx.compose.ui.Alignment.Center){CircularProgressIndicator(Modifier.size(21.dp),strokeWidth=2.5.dp)}
        NoteSaveState.Saved->Box(Modifier.size(48.dp).testTag("save-status"),contentAlignment=androidx.compose.ui.Alignment.Center){if(showSavedCheck)Icon(Icons.Default.CheckCircle,"已保存",tint=Color(0xFF34A853))}
        NoteSaveState.Failed->IconButton(onSave,modifier=Modifier.testTag("save-status")){Icon(Icons.Default.Error,"保存失败，点击重试",tint=MaterialTheme.colorScheme.error)}
        null->Spacer(Modifier.size(48.dp).testTag("save-status"))
    }
}

private data class ReaderStyle(val fontSizeSp:Float=17f,val lineHeight:Float=1.28f,val maxWidthDp:Float=820f)

@Composable private fun rememberReaderStyle():Pair<ReaderStyle,(ReaderStyle)->Unit>{
    val context=LocalContext.current;val preferences=remember(context){context.getSharedPreferences("reader_preferences",android.content.Context.MODE_PRIVATE)}
    var style by remember{mutableStateOf(ReaderStyle(preferences.getFloat("fontSizeSp",17f),preferences.getFloat("lineHeight",1.28f),preferences.getFloat("maxWidthDp",820f)))}
    val update:(ReaderStyle)->Unit={next->style=next;preferences.edit().putFloat("fontSizeSp",next.fontSizeSp).putFloat("lineHeight",next.lineHeight).putFloat("maxWidthDp",next.maxWidthDp).apply()}
    return style to update
}

/** One Markdown renderer for the whole app; also usable off the main thread. */
internal object ReaderRenderer {
    @Volatile var onNotebookLink:((String)->Unit)?=null
    @Volatile private var instance:Markwon?=null
    fun get(context:android.content.Context):Markwon=instance?:synchronized(this){instance?:createMarkdownRenderer(context.applicationContext){onNotebookLink?.invoke(it)}.also{instance=it}}
}

/** Parse and style a note body for the reader (background thread). */
private fun renderReaderDocument(body:String,markwon:Markwon):ReaderDocumentState.Ready{
    val document=MarkdownDocumentParser.parse(body)
    val spans=HashMap<String,android.text.Spanned>()
    var budget=300_000
    for(block in document.blocks){
        if(budget<=0)break
        if(block.kind==MarkdownBlockKind.Blank||block.kind==MarkdownBlockKind.Table)continue
        if(NotebookReferenceSyntax.parse(block.text).isNotEmpty())continue
        val display=NotebookAssetSyntax.withoutImages(block.text)
        if(display.isBlank()||spans.containsKey(display))continue
        runCatching{markwon.toMarkdown(display)}.getOrNull()?.let{spans[display]=it}
        budget-=display.length
    }
    return ReaderDocumentState.Ready(document,spans)
}

/** Everything the reader needs for its first frame, prepared before opening. */
private suspend fun prepareReader(context:android.content.Context,repo:SyncRepository,note:NoteEntity){
    val position=repo.readingPosition(note.id)
    withContext(Dispatchers.Default){
        // Page pictures from 0.4.9 are no longer used.
        java.io.File(context.cacheDir,"page-snapshots").takeIf{it.exists()}?.deleteRecursively()
        if(ReaderDocumentCache.get(note.id,note.body)==null)ReaderDocumentCache.put(note.id,note.body,renderReaderDocument(note.body,ReaderRenderer.get(context)))
    }
    ReaderDocumentCache.putStart(note.id,position?.anchorUtf16Offset?.coerceIn(0,note.body.length))
}

private object ReaderDocumentCache {
    private val starts=HashMap<String,Int>()
    @Synchronized fun putStart(id:String,anchor:Int?){if(anchor==null)starts.remove(id)else starts[id]=anchor}
    @Synchronized fun takeStart(id:String)=starts.remove(id)
    private val entries=object:LinkedHashMap<String,Pair<String,ReaderDocumentState.Ready>>(16,.75f,true){override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,Pair<String,ReaderDocumentState.Ready>>?)=size>8}
    @Synchronized fun get(id:String,body:String)=entries[id]?.takeIf{it.first==body}?.second
    @Synchronized fun put(id:String,body:String,ready:ReaderDocumentState.Ready){entries[id]=body to ready}
}

private sealed interface ReaderDocumentState { data object Loading:ReaderDocumentState;data class Ready(val document:ParsedMarkdownDocument,val spans:Map<String,android.text.Spanned> = emptyMap()):ReaderDocumentState;data class Failed(val message:String):ReaderDocumentState }

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun ReadingPane(note:NoteEntity,repo:SyncRepository,steps:List<TodoStepEntity>,attachments:List<AssetEntity>,encryptedUnlocked:Boolean,onOpenNote:(String)->Unit,modifier:Modifier=Modifier,onUpdateBody:(String)->Unit={},readerAction:String?=null,onActionConsumed:()->Unit={},onTags:()->Unit={},onTable:(Int,Int)->Unit={_,_->},initialSearchQuery:String?=null){
    val allNotes by repo.notes.collectAsState(initial=emptyList())
    val noteTags by repo.tags.collectAsState(initial=emptyList())
    val readerFolders by repo.folders.collectAsState(initial=emptyList())
    val backlinks by repo.backlinks(note.id).collectAsState(initial=emptyList())
    val visibleBacklinks=backlinks.filter{link->canExposeNote(allNotes.firstOrNull{it.id==link.sourceNoteId},encryptedUnlocked,repo::isEncrypted)}
    val references=remember(note.body){NotebookReferenceSyntax.parse(note.body)}
    val referencedAssetIds=remember(note.body){NotebookAssetSyntax.images(note.body).map{it.assetId}.toSet()}
    var referenceTargets by remember(note.id){mutableStateOf<Map<String,NoteEntity>>(emptyMap())}
    var referenceAssets by remember(note.id){mutableStateOf<Map<String,AssetEntity>>(emptyMap())}
    LaunchedEffect(note.id,references.map{it.pageId}.distinct(),encryptedUnlocked){
        val targetIds=references.map{it.pageId}.distinct()
        referenceTargets=targetIds.mapNotNull{id->repo.loadNote(id)?.takeIf{target->!repo.isEncrypted(target)||encryptedUnlocked}?.let{id to it}}.toMap()
        referenceAssets=referenceTargets.keys.flatMap{repo.assetList(it)}.associateBy{it.id}
    }
    // `[[标题]]` resolves against the library like on the desktop.
    val resolveTitle=remember(allNotes){NotebookReferenceSyntax.titleResolver(allNotes.filter{it.deletedAt==null}.map{WikiLinkCandidate(it.id,it.title,it.itemType=="todo",it.updatedAt)})}
    val missingLinkContext=LocalContext.current
    fun openReference(uri:String){
        val parsed=android.net.Uri.parse(uri)
        if(parsed.host=="title"){
            val title=parsed.pathSegments.firstOrNull()?:return
            val target=resolveTitle(title)
            if(target!=null)onOpenNote(target)else android.widget.Toast.makeText(missingLinkContext,"还没有“$title”这篇笔记",android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val targetId=parsed.pathSegments.firstOrNull()?:return
        onOpenNote(targetId)
    }
    val readerContext=LocalContext.current;val latestOpenReference by rememberUpdatedState<(String)->Unit>(::openReference)
    // Building a Markwon instance (with the table plugin) per paragraph was a
    // large part of opening a long note; one renderer serves every block.
    val markwon=remember(readerContext){ReaderRenderer.get(readerContext)}
    DisposableEffect(Unit){val handler:(String)->Unit={latestOpenReference(it)};ReaderRenderer.onNotebookLink=handler;onDispose{if(ReaderRenderer.onNotebookLink===handler)ReaderRenderer.onNotebookLink=null}}
    // Reopening a note skips the loading frame: parsed documents are cached.
    var documentState by remember(note.id,note.body) { mutableStateOf<ReaderDocumentState>(ReaderDocumentCache.get(note.id,note.body)?:ReaderDocumentState.Loading) }
    LaunchedEffect(note.id,note.body) {
        if(documentState is ReaderDocumentState.Ready)return@LaunchedEffect
        val parsed = runCatching {
            withContext(Dispatchers.Default) { renderReaderDocument(note.body,markwon).also{ReaderDocumentCache.put(note.id,note.body,it)} }
        }
        documentState = parsed.fold(
            onSuccess = { it },
            onFailure = { ReaderDocumentState.Failed(it.localizedMessage ?: "Markdown 解析失败") }
        )
    }
    val ready=documentState as? ReaderDocumentState.Ready
    if(ready==null){Box(modifier,contentAlignment=androidx.compose.ui.Alignment.Center){when(val current=documentState){ReaderDocumentState.Loading->Column(horizontalAlignment=androidx.compose.ui.Alignment.CenterHorizontally){CircularProgressIndicator();Spacer(Modifier.height(10.dp));Text("正在准备长文阅读视图…",color=MaterialTheme.colorScheme.onSurfaceVariant)};is ReaderDocumentState.Failed->Column(horizontalAlignment=androidx.compose.ui.Alignment.CenterHorizontally){Icon(Icons.Default.ErrorOutline,null,tint=MaterialTheme.colorScheme.error);Text(current.message,color=MaterialTheme.colorScheme.error)};is ReaderDocumentState.Ready->Unit}};return}
    val showBody=LocalDocumentSettled.current
    val document=ready.document;val blocks=if(showBody)document.blocks else emptyList();val hasMetadata=note.folderName.isNotBlank()||note.tagIds.isNotBlank();val bodyStart=if(hasMetadata)3 else 2;val state=remember(note.id){val anchor=ReaderDocumentCache.takeStart(note.id);androidx.compose.foundation.lazy.LazyListState(anchor?.let{a->bodyStart+document.blocks.indexOfLast{it.startUtf16<=a}.coerceAtLeast(0)}?:0)};val scope=rememberCoroutineScope();val views=remember(note.id,note.body){mutableMapOf<Int,TextView>()}
    val (readerStyle,updateReaderStyle)=rememberReaderStyle();var showingOutline by remember(note.id){mutableStateOf(false)};var showingBacklinks by remember(note.id){mutableStateOf(false)};var showingSettings by remember{mutableStateOf(false)};var showingSearch by remember(note.id,initialSearchQuery){mutableStateOf(!initialSearchQuery.isNullOrBlank())};var searchQuery by remember(note.id,initialSearchQuery){mutableStateOf(initialSearchQuery.orEmpty())};var searchIndex by remember(note.id,initialSearchQuery){mutableIntStateOf(0)}
    val searchMatches=remember(note.body,searchQuery){if(searchQuery.isBlank())emptyList()else buildList{var start=0;while(size<10_000){val found=note.body.indexOf(searchQuery,start,ignoreCase=true);if(found<0)break;add(found);start=found+searchQuery.length.coerceAtLeast(1)}}}
    val speechContext=LocalContext.current
    var pendingSpeech by remember{mutableStateOf<(()->Unit)?>(null)}
    val notifyPermission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()){pendingSpeech?.invoke();pendingSpeech=null}
    // Reading aloud keeps going with the screen off; the notification carries its controls.
    fun withNotifications(action:()->Unit){
        val asked=speechContext.getSharedPreferences("editor_preferences",0)
        if(android.os.Build.VERSION.SDK_INT>=33&&speechContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=android.content.pm.PackageManager.PERMISSION_GRANTED&&!asked.getBoolean("ttsNotificationAsked",false)){
            asked.edit().putBoolean("ttsNotificationAsked",true).apply();pendingSpeech=action;notifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }else action()
    }
    /** [fromBlock] with a view reads from the selection to the end (or just the selection); no view reads the whole note. */
    fun speak(fromBlock:Int,view:TextView?,selectionOnly:Boolean){
        val settings=repo.ttsSettings()
        if(!settings.configured){android.widget.Toast.makeText(speechContext,"请先在 设置 → 语音朗读 里填写接口和 API Key",android.widget.Toast.LENGTH_LONG).show();return}
        val rendered=view?.text?.toString().orEmpty()
        val selStart=(view?.selectionStart?:0).coerceIn(0,rendered.length)
        val selEnd=(view?.selectionEnd?:rendered.length).coerceIn(selStart,rendered.length)
        val firstText=if(view==null)"" else if(selectionOnly&&selEnd>selStart)rendered.substring(selStart,selEnd)else rendered.substring(selStart)
        // Where each block's text sits in the spoken text and in the Markdown, to follow the voice through the note.
        val spans=ArrayList<SpokenSpan>()
        val sourceOfView=if(view!=null)blocks.getOrNull(fromBlock)?.let{b->b.startUtf16+(selStart.toDouble()/rendered.length.coerceAtLeast(1)*b.text.length).roundToInt()} else null
        val sourceEndOfView=if(view!=null)blocks.getOrNull(fromBlock)?.endUtf16 else null
        withNotifications{scope.launch{
            val pieces=withContext(Dispatchers.Default){
                val text=buildString{
                    if(view==null&&note.title.isNotBlank()){spans+=SpokenSpan(0,0,0);append(note.title).append("。\n")}
                    if(sourceOfView!=null&&sourceEndOfView!=null)spans+=SpokenSpan(length,sourceOfView,sourceEndOfView-sourceOfView)
                    append(firstText).append('\n')
                    val restBlocks=document.blocks.drop(if(view==null)fromBlock else fromBlock+1).filter{it.kind!=MarkdownBlockKind.Blank}
                    if(selectionOnly&&view!=null)Unit else restBlocks.forEach{b->
                        spans+=SpokenSpan(length,b.startUtf16,b.endUtf16-b.startUtf16)
                        append(TtsText.plainText(NotebookAssetSyntax.withoutImages(b.text))).append('\n')
                    }
                }
                TtsText.splitWithStarts(text,max=settings.api.chunkLimit).map{it to spans.sourceOffsetAt(text.length,it.start)}
            }
            val segments=pieces.map{it.first.text}
            if(segments.isEmpty())android.widget.Toast.makeText(speechContext,"没有可朗读的文字",android.widget.Toast.LENGTH_SHORT).show()
            else{TtsPlayer.dismissError();TtsPlayer.start(speechContext,note.title.ifBlank{"无标题"},segments,settings,note.id,pieces.map{it.second})}
        }}
    }
    LaunchedEffect(readerAction){when(readerAction){"speak"->speak(0,null,false);"outline"->showingOutline=true;"find"->showingSearch=true;"backlinks"->showingBacklinks=true;"settings"->showingSettings=true};if(readerAction!=null)onActionConsumed()}
    fun navigateSearch(delta:Int){if(searchMatches.isEmpty())return;searchIndex=(searchIndex+delta).mod(searchMatches.size);val offset=searchMatches[searchIndex];val blockIndex=blocks.indexOfLast{it.startUtf16<=offset}.coerceAtLeast(0);launchScroll(scope,state,bodyStart+blockIndex)}
    var restored by remember(note.id){mutableStateOf(false)};val latestRestored by rememberUpdatedState(restored)
    fun capturedPosition():Pair<Int,Double>{
        val first=state.firstVisibleItemIndex;val viewport=state.layoutInfo.viewportSize.height.coerceAtLeast(1);if(first<bodyStart)return 0 to 0.0
        val blockIndex=first-bodyStart;if(blockIndex !in blocks.indices)return note.body.length to 0.0;val block=blocks[blockIndex];val view=views[blockIndex];val layout=view?.layout
        if(layout==null||view.text.isEmpty())return block.startUtf16 to 0.0
        val localY=state.firstVisibleItemScrollOffset.coerceIn(0,maxOf(0,layout.height-1));val line=layout.getLineForVertical(localY);val renderedOffset=layout.getLineStart(line);val sourceOffset=(renderedOffset.toDouble()/view.text.length.coerceAtLeast(1)*block.text.length).roundToInt().coerceIn(0,block.text.length);val fraction=((layout.getLineTop(line)-localY).toDouble()/viewport).coerceIn(-1.0,1.0)
        return (block.startUtf16+sourceOffset).coerceIn(0,note.body.length) to fraction
    }
    LaunchedEffect(note.id,note.body,showBody){
        if(!showBody)return@LaunchedEffect
        if(!initialSearchQuery.isNullOrBlank()&&searchMatches.isNotEmpty()){
            val offset=searchMatches.first()
            val blockIndex=blocks.indexOfLast{it.startUtf16<=offset}.coerceAtLeast(0)
            withContext(Dispatchers.Main.immediate){state.scrollToItem(bodyStart+blockIndex)}
            restored=true
            return@LaunchedEffect
        }
        val position=repo.readingPosition(note.id);if(position!=null&&note.body.isNotEmpty()){
            val anchor=position.anchorUtf16Offset.coerceIn(0,note.body.length);val blockIndex=blocks.indexOfLast{it.startUtf16<=anchor}.coerceAtLeast(0);val itemIndex=bodyStart+blockIndex;withContext(Dispatchers.Main.immediate){state.scrollToItem(itemIndex)}
            for(attempt in 0 until 30){val view=views[blockIndex];val layout=view?.layout;if(layout!=null&&view.text.isNotEmpty()){val block=blocks[blockIndex];val sourceLocal=(anchor-block.startUtf16).coerceIn(0,block.text.length);val rendered=(sourceLocal.toDouble()/block.text.length.coerceAtLeast(1)*view.text.length).roundToInt().coerceIn(0,maxOf(0,view.text.length-1));val line=layout.getLineForOffset(rendered);val viewport=state.layoutInfo.viewportSize.height.coerceAtLeast(1);val desired=(layout.getLineTop(line)-position.viewportOffsetFraction*viewport).roundToInt().coerceAtLeast(0);withContext(Dispatchers.Main.immediate){state.scrollToItem(itemIndex,desired)};break};delay(16)}
        }
        restored=true
    }
    LaunchedEffect(note.id,restored,blocks){if(restored)snapshotFlow{state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset}.collectLatest{delay(450);val (anchor,fraction)=capturedPosition();repo.recordReadingPosition(note.id,anchor,fraction)}}
    DisposableEffect(note.id){onDispose{if(latestRestored){val (anchor,fraction)=capturedPosition();repo.recordReadingPosition(note.id,anchor,fraction)}}}
    // Read aloud, the page follows the voice and the spoken place counts as the place seen (so it syncs as the reading position).
    val spoken by TtsPlayer.state.collectAsState()
    val followed=if(spoken.noteId==note.id&&spoken.phase!=TtsPhase.Idle)spoken.position else -1
    LaunchedEffect(note.id,followed,restored,blocks){
        if(followed<0||!restored||blocks.isEmpty())return@LaunchedEffect
        val anchor=followed.coerceIn(0,note.body.length)
        repo.recordReadingPosition(note.id,anchor,0.0)
        if(state.isScrollInProgress)return@LaunchedEffect
        val blockIndex=blocks.indexOfLast{it.startUtf16<=anchor}.coerceAtLeast(0);val itemIndex=bodyStart+blockIndex
        state.scrollToItem(itemIndex)
        for(attempt in 0 until 30){
            val view=views[blockIndex];val layout=view?.layout
            if(layout!=null&&view.text.isNotEmpty()){
                val block=blocks[blockIndex];val sourceLocal=(anchor-block.startUtf16).coerceIn(0,block.text.length)
                val rendered=(sourceLocal.toDouble()/block.text.length.coerceAtLeast(1)*view.text.length).roundToInt().coerceIn(0,maxOf(0,view.text.length-1))
                state.scrollToItem(itemIndex,layout.getLineTop(layout.getLineForOffset(rendered)).coerceAtLeast(0));break
            }
            delay(16)
        }
    }
    Box(modifier){LazyColumn(Modifier.fillMaxSize(),state=state,contentPadding=PaddingValues(top=if(showingSearch)64.dp else 0.dp,bottom=36.dp),horizontalAlignment=androidx.compose.ui.Alignment.CenterHorizontally){
        item(key="reader-tools"){Text(java.text.SimpleDateFormat("yyyy/M/d HH:mm",Locale.CHINA).format(Date(note.createdAt)),Modifier.fillMaxWidth().padding(top=8.dp),fontSize=13.sp,lineHeight=18.sp,color=MaterialTheme.colorScheme.onSurfaceVariant)}
        item(key="note-title"){Text(note.title.ifBlank{"无标题"},fontSize=32.sp,lineHeight=42.sp,fontWeight=FontWeight.Bold,modifier=Modifier.fillMaxWidth().widthIn(max=readerStyle.maxWidthDp.dp).padding(top=8.dp,bottom=4.dp).testTag("reader-note-${note.id}"))}
        if(hasMetadata)item(key="note-folder"){FlowRow(Modifier.fillMaxWidth().widthIn(max=readerStyle.maxWidthDp.dp),horizontalArrangement=Arrangement.spacedBy(8.dp),verticalArrangement=Arrangement.Center){Box(Modifier.heightIn(min=48.dp),contentAlignment=androidx.compose.ui.Alignment.CenterStart){Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(4.dp)){Icon(Icons.Default.FolderOpen,null,Modifier.size(16.dp),tint=MaterialTheme.colorScheme.onSurfaceVariant);Text(readerFolders.firstOrNull{it.id==note.folderId}?.name?:note.folderName,style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)}};noteTags.filter{it.id in note.tagIds.split(',')}.forEach{tag->ReferenceMetaChip(tag.name,null,onTags)};if(note.tagIds.isBlank()&&!repo.isEncrypted(note))ReferenceMetaChip("添加标签",Icons.Default.Add,onTags)}}
        if(blocks.isEmpty()&&showBody)item(key="empty-note"){Text("暂无正文",Modifier.fillMaxWidth().widthIn(max=readerStyle.maxWidthDp.dp).padding(vertical=24.dp),color=MaterialTheme.colorScheme.onSurfaceVariant)}
        items(blocks.size,key={"note-markdown-${blocks[it].id}"}){index->
            val block=blocks[index]
            if(block.kind==MarkdownBlockKind.Blank)Spacer(Modifier.fillMaxWidth().height(8.dp))else{
                val expandedMarkdown=remember(block.text,referenceTargets,allNotes,encryptedUnlocked,resolveTitle){NotebookReferenceSyntax.forDisplay(block.text,pageTitle={id->allNotes.firstOrNull{it.id==id}?.takeIf{canExposeNote(it,encryptedUnlocked,repo::isEncrypted)}?.title},targetContent={reference->referenceTargets[reference.pageId]?.let{NotebookReferenceSyntax.extractTarget(it.body,reference)}},resolveTitle=resolveTitle)}
                val imageRefs=remember(expandedMarkdown){NotebookAssetSyntax.images(expandedMarkdown)}
                val displayMarkdown=remember(expandedMarkdown){NotebookAssetSyntax.withoutImages(expandedMarkdown)}
                Column(Modifier.fillMaxWidth().widthIn(max=readerStyle.maxWidthDp.dp).padding(vertical=if(index==0)12.dp else 0.dp)){
                    if(block.kind==MarkdownBlockKind.Table){
                        Surface(shape=MaterialTheme.shapes.medium,color=MaterialTheme.colorScheme.surfaceVariant,modifier=Modifier.fillMaxWidth().clickable{onTable(block.startUtf16,block.endUtf16)}){Column(Modifier.padding(16.dp)){Row{Text("表格",Modifier.weight(1f),fontWeight=FontWeight.SemiBold);IconButton({onTable(block.startUtf16,block.endUtf16)}){Icon(Icons.Default.OpenInFull,"全屏表格")}};val table=remember(displayMarkdown){runCatching{MarkdownTable.parse(displayMarkdown)}.getOrNull()?.takeIf{it.rows.isNotEmpty()}};if(table!=null)ReaderTable(table,readerStyle.fontSizeSp,Modifier.fillMaxWidth().padding(top=10.dp))else MarkdownView(displayMarkdown,Modifier.fillMaxWidth().padding(top=10.dp),style=readerStyle,renderer=markwon)}}

                    }else if(block.kind==MarkdownBlockKind.List&&block.text.lines().all{it.isBlank()||Regex("^[ \t]*[-+*] \\[[ xX]] .*").matches(it)}){
                        var lineOffset=block.startUtf16
                        block.text.lines().filter(String::isNotBlank).forEach{line->val at=lineOffset;lineOffset+=line.length+1;val match=Regex("^[ \t]*[-+*] \\[([ xX])] (.*)").find(line)!!;val checked=match.groupValues[1].equals("x",true);Row(Modifier.fillMaxWidth(),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){Checkbox(checked,{next->val marker=at+line.indexOf('[')+1;onUpdateBody(note.body.replaceRange(marker,marker+1,if(next)"x" else " "))},enabled=note.deletedAt==null);Text(match.groupValues[2],textDecoration=if(checked)androidx.compose.ui.text.style.TextDecoration.LineThrough else null,color=if(checked)MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)}}
                    }else if(displayMarkdown.isNotBlank())MarkdownView(markdown=displayMarkdown,modifier=Modifier.fillMaxWidth(),style=readerStyle,highlightQuery=searchQuery,onNotebookLink=::openReference,onViewReady={views[index]=it},onViewReleased={if(views[index]===it)views.remove(index)},renderer=markwon,prerendered=ready.spans[displayMarkdown],onSpeak={view,selectionOnly->speak(index,view,selectionOnly)})
                    val blockReferences=references.filter{it.start in block.startUtf16 until block.endUtf16}
                    if(blockReferences.isNotEmpty())FlowRow(Modifier.padding(top=6.dp),horizontalArrangement=Arrangement.spacedBy(6.dp)){
                        blockReferences.forEach{reference->
                            val title=allNotes.firstOrNull{it.id==reference.pageId}?.takeIf{canExposeNote(it,encryptedUnlocked,repo::isEncrypted)}?.title?.ifBlank{"无标题"}?:reference.alias?:"关联页面"
                            AssistChip(onClick={onOpenNote(reference.pageId)},label={Text(if(reference.embed)"打开嵌入：$title" else "打开：$title",maxLines=1)},leadingIcon={Icon(Icons.Default.OpenInNew,null)},modifier=Modifier.testTag("open-reference-${reference.pageId}"))
                        }
                    }
                    imageRefs.forEach{image->(attachments.firstOrNull{it.id==image.assetId}?:referenceAssets[image.assetId])?.let{asset->AttachmentView(asset,caption=image.title?:asset.caption?:image.alt.takeIf(String::isNotBlank))}}
                }
            }
        }
        if(showBody&&note.itemType=="todo"&&steps.isNotEmpty()){item(key="todo-divider"){HorizontalDivider(Modifier.widthIn(max=readerStyle.maxWidthDp.dp))};items(steps,key={"read-step-${it.id}"}){step->Row(Modifier.fillMaxWidth().widthIn(max=readerStyle.maxWidthDp.dp),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){Icon(if(step.checked)Icons.Default.CheckBox else Icons.Default.CheckBoxOutlineBlank,null);Text(step.text,Modifier.padding(8.dp))}}}
        if(showBody)items(attachments.filter{it.id !in referencedAssetIds},key={"read-asset-${it.id}"}){Box(Modifier.fillMaxWidth().widthIn(max=readerStyle.maxWidthDp.dp)){AttachmentView(it)}}
    };ReaderScrollIndicator(state);TtsReaderBar(note.id,Modifier.align(androidx.compose.ui.Alignment.BottomCenter).padding(horizontal=12.dp,vertical=10.dp),{repo.saveTtsSettings(repo.ttsSettings().copy(speed=it))});if(showingSearch)Surface(Modifier.align(androidx.compose.ui.Alignment.TopCenter).fillMaxWidth().widthIn(max=readerStyle.maxWidthDp.dp).padding(vertical=4.dp),shape=MaterialTheme.shapes.large,tonalElevation=4.dp){Row(Modifier.padding(horizontal=10.dp),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){OutlinedTextField(searchQuery,{searchQuery=it;searchIndex=0},Modifier.weight(1f),singleLine=true,label={Text("搜索当前文档")});Text(if(searchMatches.isEmpty())"0/0" else "${searchIndex+1}/${searchMatches.size}",Modifier.padding(horizontal=8.dp),style=MaterialTheme.typography.labelMedium);IconButton({navigateSearch(-1)},enabled=searchMatches.isNotEmpty()){Icon(Icons.Default.KeyboardArrowUp,"上一个")};IconButton({navigateSearch(1)},enabled=searchMatches.isNotEmpty()){Icon(Icons.Default.KeyboardArrowDown,"下一个")};IconButton({showingSearch=false;searchQuery="";searchIndex=0}){Icon(Icons.Default.Close,"关闭搜索")}}}}
    if(showingOutline)ModalBottomSheet(onDismissRequest={showingOutline=false}){if(document.headings.isEmpty())Text("添加标题后，这里会出现目录",Modifier.padding(24.dp),color=MaterialTheme.colorScheme.onSurfaceVariant);Text("目录",Modifier.padding(horizontal=20.dp,vertical=8.dp),style=MaterialTheme.typography.titleLarge);val reading=blocks.getOrNull(state.firstVisibleItemIndex-bodyStart)?.startUtf16;val active=if(reading==null)-1 else activeHeadingIndex(document.headings,reading);val listState=rememberLazyListState(maxOf(0,active-2));LazyColumn(Modifier.fillMaxWidth().heightIn(max=520.dp),listState){itemsIndexed(document.headings,key={_,h->h.blockId}){index,heading->OutlineRow(heading.title,heading.level,index==active,2){val blockIndex=blocks.indexOfFirst{it.id==heading.blockId};if(blockIndex>=0)launchScroll(scope,state,bodyStart+blockIndex);showingOutline=false}}};Spacer(Modifier.height(24.dp))}
    if(showingBacklinks)ModalBottomSheet(onDismissRequest={showingBacklinks=false}){Text("链接到此页",Modifier.padding(horizontal=20.dp,vertical=8.dp),style=MaterialTheme.typography.titleLarge);if(visibleBacklinks.isEmpty())Text("还没有其他可查看的页面引用这里",Modifier.padding(20.dp),color=MaterialTheme.colorScheme.onSurfaceVariant)else LazyColumn(Modifier.fillMaxWidth().heightIn(max=520.dp)){items(visibleBacklinks,key={it.id}){link->val source=allNotes.firstOrNull{it.id==link.sourceNoteId};ListItem(headlineContent={Text(source?.title?.ifBlank{"无标题"}?:"已删除页面")},supportingContent={Text(when{link.id.contains(":title:")->"以标题链接到此页";link.targetKind=="block"->"引用了内容块";link.targetKind=="group"->"引用了连续内容";else->"引用了此页面"})},leadingContent={Icon(if(link.embed)Icons.Default.DynamicFeed else Icons.Default.Link,null)},modifier=Modifier.clickable{showingBacklinks=false;openReference("notebook://page/${link.sourceNoteId}")})}};Spacer(Modifier.height(24.dp))}
    if(showingSettings)ReaderSettingsDialog(readerStyle,{showingSettings=false}){updateReaderStyle(it);showingSettings=false}
}

@Composable
private fun ReaderSettingsDialog(current: ReaderStyle, onDismiss: () -> Unit, onConfirm: (ReaderStyle) -> Unit) {
    var draft by remember { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("阅读设置") },
        text = { ReaderStyleFields(draft) { draft = it } },
        confirmButton = { Button({ onConfirm(draft) }) { Text("保存") } },
        dismissButton = { TextButton(onDismiss) { Text("取消") } },
    )
}

@Composable
internal fun ReadingSettingsScreen(onBack: () -> Unit) {
    val (current, save) = rememberReaderStyle()
    var draft by remember { mutableStateOf(current) }
    SettingsScreen("阅读排版", onBack) {
        SettingsSection("正文") {
            Column(Modifier.padding(16.dp)) { ReaderStyleFields(draft) { draft = it } }
        }
        Button({ save(draft); onBack() }, Modifier.fillMaxWidth()) { Text("保存") }
    }
}

@Composable
private fun ReaderStyleFields(style: ReaderStyle, update: (ReaderStyle) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("字号 ${style.fontSizeSp.roundToInt()} sp")
        Slider(style.fontSizeSp, { update(style.copy(fontSizeSp = it)) }, valueRange = 13f..30f, steps = 16)
        Text("行高 ${String.format(Locale.ROOT, "%.2f", style.lineHeight)}")
        Slider(style.lineHeight, { update(style.copy(lineHeight = it)) }, valueRange = 1.05f..1.8f)
        Text("正文最大宽度 ${style.maxWidthDp.roundToInt()} dp")
        Slider(style.maxWidthDp, { update(style.copy(maxWidthDp = it)) }, valueRange = 480f..1200f, steps = 8)
    }
}

private fun launchScroll(scope:kotlinx.coroutines.CoroutineScope,state:androidx.compose.foundation.lazy.LazyListState,item:Int){scope.launch{state.scrollToItem(item)}}

/**
 * Fixed-size thumb positioned by an estimated pixel offset. Sizing the thumb by
 * "visible items / total items" made it grow and shrink while scrolling past
 * images and paragraphs of different heights. The position is read only in the
 * layout phase, so scrolling does not recompose the reader.
 */
@Composable private fun BoxScope.ReaderScrollIndicator(state:androidx.compose.foundation.lazy.LazyListState){
    val scrollable by remember(state){derivedStateOf{state.canScrollForward||state.canScrollBackward}}
    if(!scrollable)return
    val progress=remember(state){derivedStateOf{
        val info=state.layoutInfo;val items=info.visibleItemsInfo
        if(items.isEmpty())0f
        else if(!state.canScrollForward)1f
        else if(!state.canScrollBackward)0f
        else{
            val average=items.sumOf{it.size}.toFloat()/items.size
            val viewport=(info.viewportEndOffset-info.viewportStartOffset).toFloat().coerceAtLeast(1f)
            val estimatedTotal=(average*info.totalItemsCount).coerceAtLeast(viewport+1f)
            ((state.firstVisibleItemIndex*average+state.firstVisibleItemScrollOffset)/(estimatedTotal-viewport)).coerceIn(0f,1f)
        }
    }}
    var active by remember{mutableStateOf(false)}
    val scrolling=state.isScrollInProgress
    LaunchedEffect(scrolling){if(scrolling)active=true else{delay(1_000);active=false}}
    val alpha by androidx.compose.animation.core.animateFloatAsState(if(active)1f else 0f,androidx.compose.animation.core.tween(if(active)120 else 400),label="reader-scroll")
    val thumb=36.dp
    BoxWithConstraints(Modifier.align(androidx.compose.ui.Alignment.CenterEnd).fillMaxHeight().width(7.dp).padding(end=2.dp,top=4.dp,bottom=4.dp).graphicsLayer{this.alpha=alpha}){
        val travel=maxHeight-thumb
        Box(Modifier.align(androidx.compose.ui.Alignment.TopEnd).width(4.dp).height(thumb).offset{IntOffset(0,(travel.toPx()*progress.value).roundToInt())}.background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha=.5f),MaterialTheme.shapes.small))
    }
}

internal fun createMarkdownRenderer(context:android.content.Context,onNotebookLink:(String)->Unit={}):Markwon=Markwon.builder(context)
    .usePlugin(SoftBreakAddsNewLinePlugin.create())
    .usePlugin(StrikethroughPlugin.create())
    .usePlugin(TablePlugin.create(context))
    .usePlugin(object:io.noties.markwon.AbstractMarkwonPlugin(){
        override fun configureTheme(builder:io.noties.markwon.core.MarkwonTheme.Builder){builder.headingBreakHeight(0);builder.headingTextSizeMultipliers(floatArrayOf(26f/17f,22f/17f,18f/17f,1f,1f,1f))}
        override fun configureConfiguration(builder:io.noties.markwon.MarkwonConfiguration.Builder){
            val defaultResolver=io.noties.markwon.LinkResolverDef()
            builder.linkResolver{view,link->if(link.startsWith("notebook://page/"))onNotebookLink(link)else defaultResolver.resolve(view,link)}
        }
    })
    .build()

internal fun configureMarkdownTextView(view:TextView){
    view.isSingleLine=false
    view.setHorizontallyScrolling(false)
    // setTextIsSelectable installs ArrowKeyMovementMethod. Apply the link
    // movement method afterwards so links remain tappable while long-press
    // selection and copying still work.
    view.setTextIsSelectable(true)
    view.linksClickable=true
    view.movementMethod=LinkMovementMethod.getInstance()
    view.importantForAccessibility=android.view.View.IMPORTANT_FOR_ACCESSIBILITY_YES
}

@Composable private fun MarkdownView(markdown:String,modifier:Modifier=Modifier,style:ReaderStyle=ReaderStyle(),highlightQuery:String="",onNotebookLink:(String)->Unit={},onViewReady:(TextView)->Unit={},onViewReleased:(TextView)->Unit={},renderer:Markwon?=null,prerendered:android.text.Spanned?=null,onSpeak:((TextView,Boolean)->Unit)?=null){val context=LocalContext.current;val latestSpeak by rememberUpdatedState(onSpeak);val color=MaterialTheme.colorScheme.onBackground.toArgb();val highlight=MaterialTheme.colorScheme.tertiaryContainer.toArgb();val latestNotebookLink by rememberUpdatedState(onNotebookLink);val markwon=renderer?:remember(context){createMarkdownRenderer(context){latestNotebookLink(it)}};val holder=remember{arrayOfNulls<TextView>(1)};DisposableEffect(Unit){onDispose{holder[0]?.let(onViewReleased)}};AndroidView(factory={TextView(it).apply{holder[0]=this;configureMarkdownTextView(this);if(onSpeak!=null)installSpeakMenu{view,selectionOnly->latestSpeak?.invoke(view,selectionOnly)}}},update={view->view.setTextColor(color);view.setTextSize(TypedValue.COMPLEX_UNIT_SP,style.fontSizeSp);view.setLineSpacing(0f,style.lineHeight);val renderKey=Triple(markdown,style.fontSizeSp,highlightQuery);if(view.tag!=renderKey){if(prerendered!=null&&highlightQuery.isBlank())markwon.setParsedMarkdown(view,prerendered)else markwon.setMarkdown(view,markdown);if(highlightQuery.isNotBlank()){val highlighted=SpannableString(view.text);var start=0;while(start<highlighted.length){val found=highlighted.toString().indexOf(highlightQuery,start,ignoreCase=true);if(found<0)break;highlighted.setSpan(BackgroundColorSpan(highlight),found,found+highlightQuery.length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);start=found+highlightQuery.length.coerceAtLeast(1)};view.text=highlighted};view.tag=renderKey};onViewReady(view)},modifier=modifier)}

/** Known image proportions, from metadata or a bounds-only decode (cached). */
private val imageRatioCache=java.util.concurrent.ConcurrentHashMap<String,Float>()
internal fun imageAspectRatio(asset:AssetEntity,file:java.io.File):Float?{
    val w=asset.width;val h=asset.height
    if(w!=null&&h!=null&&w>0&&h>0)return w.toFloat()/h
    val key=file.absolutePath+":"+file.length()
    imageRatioCache[key]?.let{return it.takeIf{r->r>0f}}
    val options=android.graphics.BitmapFactory.Options().apply{inJustDecodeBounds=true}
    runCatching{android.graphics.BitmapFactory.decodeFile(file.absolutePath,options)}
    val ratio=if(options.outWidth>0&&options.outHeight>0)options.outWidth.toFloat()/options.outHeight else 0f
    imageRatioCache[key]=ratio
    return ratio.takeIf{it>0f}
}

@Composable internal fun AttachmentView(asset:AssetEntity,caption:String?=asset.caption){val context=LocalContext.current;val file=asset.localPath?.let{java.io.File(it)};fun open(){if(file?.isFile!=true)return;val uri=FileProvider.getUriForFile(context,"${context.packageName}.files",file);runCatching{context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri,asset.mimeType).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))}};if(asset.kind=="image"&&file?.isFile==true)Column(Modifier.fillMaxWidth().padding(vertical=6.dp),horizontalAlignment=when(asset.alignment){"center"->androidx.compose.ui.Alignment.CenterHorizontally;"right"->androidx.compose.ui.Alignment.End;else->androidx.compose.ui.Alignment.Start}){AsyncImage(file,asset.filename,Modifier.fillMaxWidth().then(asset.displayWidth?.let{Modifier.widthIn(max=it.coerceIn(80,1200).dp)}?:Modifier).heightIn(max=720.dp).then(imageAspectRatio(asset,file)?.let{Modifier.aspectRatio(it)}?:Modifier).clickable{open()},contentScale=androidx.compose.ui.layout.ContentScale.Fit);caption?.takeIf(String::isNotBlank)?.let{Text(it,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant,modifier=Modifier.padding(top=4.dp))}}else ListItem(headlineContent={Text(asset.filename,maxLines=1)},supportingContent={Text(if(file?.isFile==true)formatBytes(asset.size) else "等待下载")},leadingContent={Icon(if(asset.kind=="audio")Icons.Default.AudioFile else Icons.Default.AttachFile,null)},modifier=Modifier.clickable{open()})}

private fun formatBytes(bytes:Long)=when{bytes<1024->"$bytes B";bytes<1024*1024->String.format(Locale.getDefault(),"%.1f KB",bytes/1024.0);else->String.format(Locale.getDefault(),"%.1f MB",bytes/(1024.0*1024.0))}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun ManagementScreen(kind:String,repo:SyncRepository,folders:List<FolderEntity>,tags:List<TagEntity>,allNotes:List<NoteSummary> = emptyList(),onBack:()->Unit){
    BackHandler(onBack=onBack)
    val scope=rememberCoroutineScope()
    var name by remember{mutableStateOf("")}
    var pendingDelete by remember{mutableStateOf<Triple<String,String,Int>?>(null)}
    val isTag=kind=="tag"
    val folderType=if(kind=="todoList")"todoList" else "noteFolder"
    val title=when(kind){"todoList"->"管理待办文件夹";"tag"->"管理标签";else->"管理笔记文件夹"}
    Scaffold(topBar={TopAppBar(title={Text(title)},navigationIcon={IconButton(onBack,Modifier.minimumInteractiveComponentSize()){Icon(Icons.Default.ArrowBack,"返回")}})}){p->
        Column(Modifier.padding(p).padding(16.dp)){
            Row{
                OutlinedTextField(name,{name=it},Modifier.weight(1f),singleLine=true,label={Text(if(isTag)"新标签名称" else if(folderType=="todoList")"新待办文件夹名称" else "新文件夹名称")})
                IconButton({if(name.isNotBlank()){scope.launch{if(isTag)repo.saveTag(name.trim())else repo.saveFolder(name.trim(),folderType)};name=""}},Modifier.minimumInteractiveComponentSize()){Icon(Icons.Default.Add,"添加")}
            }
            Spacer(Modifier.height(12.dp))
            LazyColumn{
                if(!isTag)items(folders.filter{it.type==folderType},key={it.id}){item->
                    val count=allNotes.count{it.deletedAt==null&&it.folderId==item.id}
                    ListItem(
                        headlineContent={Text(item.name)},
                        supportingContent={Text(if(count==0)"空文件夹" else "包含 $count 条内容")},
                        leadingContent={Icon(if(folderType=="todoList")Icons.Default.ListAlt else Icons.Default.Folder,null)},
                        trailingContent={IconButton({pendingDelete=Triple(item.id,item.name,count)},Modifier.minimumInteractiveComponentSize()){Icon(Icons.Default.Delete,"删除 ${item.name}")}}
                    )
                }else items(tags,key={it.id}){item->
                    val count=allNotes.count{it.deletedAt==null&&it.tagIds.split(',').contains(item.id)}
                    ListItem(
                        headlineContent={Text(item.name)},
                        supportingContent={Text(if(count==0)"未使用" else "关联 $count 篇笔记")},
                        leadingContent={Icon(Icons.Default.Label,null)},
                        trailingContent={IconButton({pendingDelete=Triple(item.id,item.name,count)},Modifier.minimumInteractiveComponentSize()){Icon(Icons.Default.Delete,"删除 ${item.name}")}}
                    )
                }
            }
        }
    }
    pendingDelete?.let{(id,label,count)->
        AlertDialog(
            onDismissRequest={pendingDelete=null},
            icon={Icon(Icons.Default.Warning,null,tint=MaterialTheme.colorScheme.error)},
            title={Text("删除「$label」？")},
            text={
                Text(
                    if(isTag){
                        if(count>0)"该标签将从 $count 篇笔记上移除，笔记正文和归属不会丢失。" else "该标签当前未被任何笔记使用，可以安全删除。"
                    }else{
                        if(count>0)"删除后其中 $count 条内容不会丢失，将自动移至「未分类」。" else "该文件夹当前为空，可以安全删除。"
                    }
                )
            },
            confirmButton={
                Button(
                    {
                        scope.launch{
                            if(isTag)repo.safeDeleteTag(id)
                            else repo.safeDeleteFolder(id,deleteItems=false)
                        }
                        pendingDelete=null
                    },
                    colors=ButtonDefaults.buttonColors(containerColor=MaterialTheme.colorScheme.error)
                ){Text(if(count>0&&!isTag)"删除并保留内容" else "删除")}
            },
            dismissButton={TextButton({pendingDelete=null}){Text("取消")}}
        )
    }
}

@Composable private fun UpdateAction(state:AppUpdateViewModel){
    if(state.release==null)return
    IconButton({state.showDialog=true}){
        if(state.phase==UpdatePhase.Downloading){val fraction=state.progress.fraction;if(fraction!=null)CircularProgressIndicator(progress={fraction},modifier=Modifier.size(22.dp),strokeWidth=2.5.dp)else CircularProgressIndicator(Modifier.size(22.dp),strokeWidth=2.5.dp)}
        else Icon(if(state.phase==UpdatePhase.Ready)Icons.Default.InstallMobile else Icons.Default.SystemUpdate,if(state.phase==UpdatePhase.Ready)"继续安装更新" else "有可用更新",tint=MaterialTheme.colorScheme.primary)
    }
}

@Composable private fun UpdatePrompt(state:AppUpdateViewModel){
    val release=state.release?:return
    if(!state.showDialog)return
    AlertDialog(onDismissRequest={state.showDialog=false},icon={Icon(if(state.phase==UpdatePhase.Ready)Icons.Default.InstallMobile else Icons.Default.SystemUpdate,null)},title={Text("发现新版本 ${release.version}")},text={Column(verticalArrangement=Arrangement.spacedBy(8.dp)){
        Text("当前版本：${BuildConfig.VERSION_NAME}")
        release.notes.take(600).takeIf{it.isNotBlank()}?.let{Text(it,style=MaterialTheme.typography.bodySmall)}
        if(state.phase==UpdatePhase.Downloading){val fraction=state.progress.fraction;if(fraction!=null)LinearProgressIndicator(progress={fraction},modifier=Modifier.fillMaxWidth())else LinearProgressIndicator(Modifier.fillMaxWidth());Text(downloadLabel(state.progress),style=MaterialTheme.typography.bodySmall)}
        state.message?.let{Text(it,color=if(state.phase==UpdatePhase.Failed)MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)}
    }},confirmButton={Button(onClick=state::downloadOrInstall,enabled=state.phase!=UpdatePhase.Downloading){Text(if(state.downloaded==null)if(state.phase==UpdatePhase.Failed)"继续下载" else "下载并升级" else "继续安装")}},dismissButton={TextButton({state.showDialog=false}){Text(if(state.phase==UpdatePhase.Downloading)"后台下载" else "稍后")}})
}

private fun downloadLabel(progress:DownloadProgress):String{
    fun bytes(value:Long):String=when{
        value>=1024L*1024L -> "%.1f MB".format(Locale.US,value/1024.0/1024.0)
        value>=1024L -> "%.0f KB".format(Locale.US,value/1024.0)
        else -> "$value B"
    }
    val percent=progress.fraction?.let{"${(it*100).roundToInt()}% · "}.orEmpty()
    return if(progress.totalBytes>0)"$percent${bytes(progress.downloadedBytes)} / ${bytes(progress.totalBytes)}" else "$percent${bytes(progress.downloadedBytes)}"
}

/** Where imported files go: a folder's top level, or under the open note. */
@Composable private fun ImportTargetDialog(count:Int,folders:List<FolderEntity>,currentFolderId:String?,openNote:NoteEntity?,onDismiss:()->Unit,onImport:(FolderEntity?,NoteEntity?)->Unit){
    val options=buildList<Pair<String,Pair<FolderEntity?,NoteEntity?>>>{
        openNote?.let{note->add("“${note.title.ifBlank{"当前笔记"}}”下面" to (folders.firstOrNull{it.id==note.folderId} to note))}
        folders.sortedBy{it.sortOrder}.forEach{add(it.name to (it to null))}
        add("未分类" to (null to null))
    }
    var selected by remember{mutableStateOf(options.indexOfFirst{it.second.second==null&&it.second.first?.id==currentFolderId}.takeIf{it>=0}?:0)}
    AlertDialog(onDismissRequest=onDismiss,title={Text("导入 $count 个文件到")},text={Column(Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())){
        options.forEachIndexed{index,option->Row(Modifier.fillMaxWidth().clickable{selected=index}.padding(vertical=4.dp),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){RadioButton(selected==index,{selected=index});Text(option.first,maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)}}
        Text("支持 Markdown、.txt 和网页（.html）。.txt 保留原样换行；网页只保留结构。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant,modifier=Modifier.padding(top=8.dp))
    }},confirmButton={Button({val target=options[selected].second;onImport(target.first,target.second)}){Text("导入")}},dismissButton={TextButton(onDismiss){Text("取消")}})
}

/**
 * A file or text arrived through "Open with" / "Share": put it in 待处理 to
 * sort out later, or choose where it becomes a note.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun IncomingSheet(repo:SyncRepository,share:IncomingShare,folders:List<FolderEntity>,notes:List<NoteSummary>,onDismiss:()->Unit,onConfirm:(inbox:Boolean,folder:FolderEntity?,parent:NoteSummary?)->Unit){
    var preview by remember(share){mutableStateOf<List<Pair<String,String>>?>(null)}
    LaunchedEffect(share){preview=if(share.text!=null)listOf((share.subject?.takeIf(String::isNotBlank)?:"分享的文字") to share.text.lineSequence().map(String::trim).filter(String::isNotEmpty).take(3).joinToString(" · ").take(160)) else repo.previewIncoming(share.uris)}
    var choosing by remember{mutableStateOf(false)}
    var folder by remember{mutableStateOf<FolderEntity?>(null)}
    var parent by remember{mutableStateOf<NoteSummary?>(null)}
    var query by remember{mutableStateOf("")}
    val supported=share.text!=null||preview?.any{it.second!="不支持的格式"}==true
    ModalBottomSheet(onDismissRequest=onDismiss,sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true)){
        Column(Modifier.fillMaxWidth().padding(horizontal=20.dp).padding(bottom=24.dp)){
            Text(if(share.text!=null)"收到一段文字" else "用 Notebook 打开 ${share.uris.size} 个文件",style=MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(10.dp))
            val items=preview
            if(items==null)LinearProgressIndicator(Modifier.fillMaxWidth()) else items.take(4).forEach{(name,snippet)->
                Surface(shape=androidx.compose.foundation.shape.RoundedCornerShape(12.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh,modifier=Modifier.fillMaxWidth().padding(vertical=3.dp)){Column(Modifier.padding(12.dp)){Text(name,fontWeight=FontWeight.Medium,maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis);if(snippet.isNotBlank())Text(snippet,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant,maxLines=2,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)}}
            }
            if((items?.size?:0)>4)Text("还有 ${items!!.size-4} 个文件",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(16.dp))
            if(!choosing){
                Button({onConfirm(true,null,null)},enabled=supported,modifier=Modifier.fillMaxWidth().height(52.dp).testTag("incoming-inbox")){Icon(Icons.Default.Inbox,null);Spacer(Modifier.width(8.dp));Text("放到待处理")}
                Text("先存进“待处理”笔记库，以后再整理。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant,modifier=Modifier.padding(top=4.dp,bottom=10.dp))
                OutlinedButton({choosing=true},enabled=supported,modifier=Modifier.fillMaxWidth().height(52.dp).testTag("incoming-choose")){Icon(Icons.Default.DriveFileMove,null);Spacer(Modifier.width(8.dp));Text("选择位置，变成笔记")}
            }else{
                Text("放到笔记库",style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.primary)
                Column(Modifier.heightIn(max=200.dp).verticalScroll(androidx.compose.foundation.rememberScrollState())){
                    (listOf<FolderEntity?>(null)+folders.sortedBy{it.sortOrder}).forEach{item->Row(Modifier.fillMaxWidth().clickable{folder=item;parent=null}.padding(vertical=2.dp),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){RadioButton(parent==null&&folder?.id==item?.id,{folder=item;parent=null});Text(item?.name?:"未分类")}}
                }
                Text("或放在某篇笔记下面",style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.primary,modifier=Modifier.padding(top=10.dp))
                OutlinedTextField(query,{query=it},placeholder={Text("搜索笔记标题")},singleLine=true,modifier=Modifier.fillMaxWidth())
                val matches=remember(query,notes){if(query.isBlank())emptyList() else notes.filter{it.title.contains(query.trim(),ignoreCase=true)}.take(30)}
                Column(Modifier.heightIn(max=200.dp).verticalScroll(androidx.compose.foundation.rememberScrollState())){
                    (listOfNotNull(parent?.takeIf{p->matches.none{it.id==p.id}})+matches).forEach{note->Row(Modifier.fillMaxWidth().clickable{parent=note;folder=folders.firstOrNull{it.id==note.folderId}}.padding(vertical=2.dp),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){RadioButton(parent?.id==note.id,{parent=note;folder=folders.firstOrNull{it.id==note.folderId}});Column{Text(note.title.ifBlank{"无标题"},maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis);Text(note.folderName,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)}}}
                }
                Row(Modifier.fillMaxWidth().padding(top=12.dp),horizontalArrangement=Arrangement.End){TextButton({choosing=false}){Text("返回")};Spacer(Modifier.width(8.dp));Button({onConfirm(false,folder,parent)}){Text(if(parent!=null)"放到“${parent!!.title.take(10)}”下面" else "放到“${folder?.name?:"未分类"}”")}}
            }
        }
    }
}

/** Index of the last heading that starts at or before [offset], i.e. the section the reader or caret is in; -1 above the first heading. */
private fun activeHeadingIndex(headings:List<MarkdownHeading>,offset:Int)=headings.indexOfLast{it.sourceOffsetUtf16<=offset}

@Composable
private fun OutlineRow(title:String,level:Int,active:Boolean,maxLines:Int,onClick:()->Unit){
    val colors=MaterialTheme.colorScheme
    ListItem(
        headlineContent={Text(title,Modifier.padding(start=((level-1)*14).dp),maxLines=maxLines,fontWeight=if(active)FontWeight.SemiBold else null,color=if(active)colors.primary else androidx.compose.ui.graphics.Color.Unspecified)},
        colors=ListItemDefaults.colors(containerColor=if(active)colors.primaryContainer.copy(alpha=.5f) else androidx.compose.ui.graphics.Color.Transparent),
        modifier=Modifier.clickable(onClick=onClick)
    )
}
