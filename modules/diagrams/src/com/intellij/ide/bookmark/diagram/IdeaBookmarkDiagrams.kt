package com.intellij.ide.bookmark.diagram

import com.intellij.diagram.DiagramBuilder
import com.intellij.diagram.DiagramDataKeys
import com.intellij.diagram.DiagramNode
import com.intellij.diagram.DiagramProvider
import com.intellij.diagram.util.DiagramSelectionService
import com.intellij.ide.bookmark.BookmarkDiagramSupport
import com.intellij.ide.bookmark.BookmarkSourceNavigation
import com.intellij.ide.bookmark.DiagramSourceSelection
import com.intellij.ide.bookmark.FileBookmark
import com.intellij.ide.bookmark.LineBookmark
import com.intellij.ide.bookmark.RouteDiagramRequest
import com.intellij.ide.bookmark.RouteDiagramSession
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.LangDataKeys
import com.intellij.openapi.actionSystem.PlatformCoreDataKeys
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.graph.view.Graph2DSelectionListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassOwner
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.ui.awt.RelativePoint
import com.intellij.uml.UmlVirtualFileSystem.UmlVirtualFile
import com.intellij.uml.core.actions.ShowDiagram
import com.intellij.util.concurrency.AppExecutorUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.CompletionStage
import java.util.concurrent.atomic.AtomicLong

class IdeaBookmarkDiagrams : BookmarkDiagramSupport {
  override fun isClassDiagramAvailable(): Boolean =
    ActionManager.getInstance().getAction("NewJavaDiagram") != null && classDiagramProvider() != null

  override fun hasProvider(id: String): Boolean = DiagramProvider.findByID<Any>(id) != null

  override fun springSourceElement(project: Project, bookmark: FileBookmark): PsiElement? =
    ReadAction.compute<PsiElement?, RuntimeException> {
      (classTarget(project, bookmark)?.pointer?.element as? PsiNameIdentifierOwner)?.nameIdentifier
    }

  override fun isServicesDiagram(context: DataContext): Boolean =
    context.getData(DiagramDataKeys.BUILDER)?.provider?.id == "Microservices"

  override fun findServiceRequests(project: Project, context: DataContext) {
    val builder = context.getData(DiagramDataKeys.BUILDER)?.takeIf { it.provider.id == "Microservices" } ?: return
    CoroutineScope(builder.actionExecutor.graphDispatcher).launch {
      if (Disposer.isDisposed(builder) || project.isDisposed) return@launch
      val edge = DiagramSelectionService.getInstance().getSingleSelectedEdge(builder)
      if (edge != null) {
        // The native Services provider opens the requests in Find from this entry point.
        edge.navigationElements
      } else {
        ApplicationManager.getApplication().invokeLater {
          if (!project.isDisposed) Messages.showInfoMessage(project, "请选择服务图中的一条连接线。", "服务图")
        }
      }
    }
  }

  override fun hasDiagramContext(context: DataContext): Boolean =
    context.getData(DiagramDataKeys.BUILDER) != null

  override fun openClassDiagram(request: RouteDiagramRequest, opened: () -> Unit, selected: (String) -> Unit): RouteDiagramSession =
    ClassDiagramSession(request, opened, selected).apply { open() }

  override fun selectedSources(project: Project, context: DataContext): DiagramSourceSelection? {
    val builder = context.getData(DiagramDataKeys.BUILDER) ?: return null
    val elements = context.getData(LangDataKeys.PSI_ELEMENT_ARRAY)?.toList()
      ?.takeIf { it.isNotEmpty() } ?: DiagramSelectionService.getInstance().getSelectedNodes(builder)
        .map { it.identifyingElement as? PsiElement }
    return DiagramSourceSelection(BookmarkSourceNavigation.declarations(project, elements.map { it?.navigationElement }),
                                  builder.getUserData(ROUTE_SESSION)?.groupId)
  }
}

private val ROUTE_SESSION = Key.create<ClassDiagramSession>("bookmarks.diagram.routeSession")

private fun classDiagramProvider(): DiagramProvider<PsiElement>? = DiagramProvider.findByID("JAVA")

private data class ClassKey(val url: String, val name: String)

private fun classKey(clazz: PsiClass): ClassKey? {
  val url = clazz.navigationElement.containingFile?.virtualFile?.takeIf { it.isInLocalFileSystem }?.url ?: return null
  return ClassKey(url, clazz.qualifiedName ?: return null)
}

private data class ClassTarget(val key: ClassKey, val pointer: SmartPsiElementPointer<PsiClass>, val declaration: Boolean)

private fun classTarget(project: Project, bookmark: FileBookmark): ClassTarget? {
  if (!bookmark.canNavigate() || bookmark.file.isDirectory) return null
  val psi = PsiManager.getInstance(project).findFile(bookmark.file) ?: return null
  val document = FileDocumentManager.getInstance().getDocument(bookmark.file) ?: return null
  val line = (bookmark as? LineBookmark)?.line
  val clazz = if (line == null) {
    (psi as? PsiClassOwner)?.classes?.singleOrNull()
  } else {
    if (line !in 0 until document.lineCount) return null
    val start = document.getLineStartOffset(line)
    val end = document.getLineEndOffset(line)
    val offset = (start until end).firstOrNull { !document.charsSequence[it].isWhitespace() } ?: start
    PsiTreeUtil.getParentOfType(psi.findElementAt(offset), PsiClass::class.java, false)
  } ?: return null
  val key = classKey(clazz) ?: return null
  val declarationOffset = (clazz as PsiNameIdentifierOwner).nameIdentifier?.textOffset
  val declaration = declarationOffset != null && declarationOffset in 0..document.textLength &&
    line == document.getLineNumber(declarationOffset)
  return ClassTarget(key, SmartPointerManager.createPointer(clazz), declaration)
}

private class ClassDiagramSession(
  private val request: RouteDiagramRequest,
  private val opened: () -> Unit,
  private val selected: (String) -> Unit,
) : RouteDiagramSession {
  val groupId: String get() = request.groupId
  private val project = request.project
  private val scope = CoroutineScope(SupervisorJob())
  @Volatile private var builder: DiagramBuilder? = null
  @Volatile private var currentId = request.currentId
  @Volatile private var follow = request.follow
  @Volatile private var targets = emptyMap<String, ClassTarget>()
  private var applyingSelection = false
  private val selectionRevision = AtomicLong()
  private val listener = Graph2DSelectionListener {
    val active = builder ?: return@Graph2DSelectionListener
    if (!applyingSelection) {
      val revision = selectionRevision.incrementAndGet()
      scope.launch(active.actionExecutor.graphDispatcher) {
        // A native multi-selection fires an event for each changed node.
        delay(75)
        if (selectionRevision.get() == revision) selectionChanged(active)
      }
    }
  }

  fun open() {
    ReadAction.nonBlocking<Map<String, ClassTarget>> {
      request.bookmarks.mapNotNull { (id, bookmark) -> classTarget(project, bookmark)?.let { id to it } }.toMap()
    }.inSmartMode(project).expireWith(this).finishOnUiThread(ModalityState.defaultModalityState()) { resolved ->
      targets = resolved
      val provider = classDiagramProvider()
      if (provider == null || ActionManager.getInstance().getAction("NewJavaDiagram") == null) return@finishOnUiThread
      val root = resolved[request.rootId]?.pointer?.element
      if (root == null) {
        Messages.showInfoMessage(project, "类图根书签无法定位到类。请选择一个类声明或类里的方法，再以本站为根打开。", "书签阅读工作台")
        return@finishOnUiThread
      }
      val context = SimpleDataContext.builder().add(CommonDataKeys.PROJECT, project)
        .add(PlatformCoreDataKeys.CONTEXT_COMPONENT, request.component)
        .add(CommonDataKeys.PSI_ELEMENT, root)
        .add(CommonDataKeys.PSI_FILE, root.containingFile)
        .add(CommonDataKeys.VIRTUAL_FILE, root.containingFile.virtualFile)
        .add(LangDataKeys.PSI_ELEMENT_ARRAY, resolved.values.distinctBy { it.key }.mapNotNull { it.pointer.element }.toTypedArray<PsiElement>())
        .build()
      val action = object : ShowDiagram() {
        override fun getForcedProvider() = provider

        override fun afterDiagramIsShown(
          originalElement: Any?,
          additionalElements: MutableCollection<Any>,
          builder: DiagramBuilder,
          file: UmlVirtualFile,
          popupLocation: RelativePoint,
        ): CompletionStage<Void> =
          super.afterDiagramIsShown(originalElement, additionalElements, builder, file, popupLocation).thenRun {
            attach(builder)
          }
      }
      ActionUtil.invokeAction(action, context, "Bookmarks.RouteDiagram", null, null)
    }.submit(AppExecutorUtil.getAppExecutorService())
  }

  private fun attach(model: DiagramBuilder) {
    val active = model.editor?.viewBuilder ?: model
    scope.launch(active.actionExecutor.graphDispatcher) {
      if (Disposer.isDisposed(active)) return@launch
      builder = active
      active.putUserData(ROUTE_SESSION, this@ClassDiagramSession)
      active.graph.addGraph2DSelectionListener(listener)
      if (follow) focusNode(active, currentId)
      ApplicationManager.getApplication().invokeLater({ if (!Disposer.isDisposed(this@ClassDiagramSession) && !project.isDisposed) opened() })
    }
  }

  override fun focus(bookmarkId: String, follow: Boolean) {
    if (currentId == bookmarkId && this.follow == follow) return
    currentId = bookmarkId
    this.follow = follow
    val active = builder ?: return
    if (follow) scope.launch(active.actionExecutor.graphDispatcher) {
      if (!Disposer.isDisposed(active) && currentId == bookmarkId && this@ClassDiagramSession.follow) focusNode(active, bookmarkId)
    }
  }

  private fun focusNode(active: DiagramBuilder, id: String) {
    val key = targets[id]?.key ?: return
    val node = ReadAction.compute<DiagramNode<*>?, RuntimeException> {
      active.nodeObjects.firstOrNull { (it.identifyingElement as? PsiClass)?.let(::classKey) == key }
    } ?: return
    val selection = DiagramSelectionService.getInstance()
    val selectedNodes = selection.getSelectedNodes(active)
    val selectedEdges = selection.getSelectedEdges(active)
    if (selectedNodes.singleOrNull() != node || selectedEdges.isNotEmpty()) {
      selectionRevision.incrementAndGet()
      applyingSelection = true
      try {
        selectedNodes.forEach { selection.setSelected(active, it, false) }
        selectedEdges.forEach { selection.setSelected(active, it, false) }
        selection.setSelected(active, node, true)
      } finally {
        applyingSelection = false
      }
    }
    val bounds = active.getNode(node)?.let { active.graph.getRealizer(it)?.boundingBox }
    if (bounds != null && !active.view.visibleRect2D.contains(bounds)) {
      active.view.setCenter(bounds.centerX, bounds.centerY)
    }
    active.updateView()
  }

  private fun selectionChanged(active: DiagramBuilder) {
    if (Disposer.isDisposed(active)) return
    val selection = DiagramSelectionService.getInstance()
    if (selection.getSelectedEdges(active).isNotEmpty()) return
    val node = selection.getSelectedNodes(active).singleOrNull() ?: return
    val key = ReadAction.compute<ClassKey?, RuntimeException> {
      (node.identifyingElement as? PsiClass)?.let(::classKey)
    } ?: return
    val matches = targets.filterValues { it.key == key }
    if (currentId in matches) return
    val id = matches.entries.singleOrNull { it.value.declaration }?.key ?: matches.keys.singleOrNull() ?: return
    currentId = id
    ApplicationManager.getApplication().invokeLater {
      if (!Disposer.isDisposed(this) && !project.isDisposed && currentId == id) selected(id)
    }
  }

  override fun dispose() {
    scope.cancel()
    val active = builder ?: return
    builder = null
    // A separate short-lived scope releases the listener even after route cancellation.
    CoroutineScope(active.actionExecutor.graphDispatcher).launch {
      if (!Disposer.isDisposed(active)) {
        active.graph.removeGraph2DSelectionListener(listener)
        if (active.getUserData(ROUTE_SESSION) === this@ClassDiagramSession) active.putUserData(ROUTE_SESSION, null)
      }
    }
  }
}
