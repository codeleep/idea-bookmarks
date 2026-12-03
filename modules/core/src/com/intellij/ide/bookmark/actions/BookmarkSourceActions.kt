package com.intellij.ide.bookmark.actions

import com.intellij.ide.bookmark.*
import com.intellij.ide.bookmark.ui.*
import com.intellij.ide.bookmark.ui.tree.BookmarkNode
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import javax.swing.JMenu
import javax.swing.JMenuItem

class BookmarkSourceActionsGroup : ActionGroup("源码分析", true), DumbAware {
  override fun getChildren(event: AnActionEvent?): Array<AnAction> = BookmarkSourceMenus.actions()
}

object BookmarkSourceMenus {
  private fun selectedId(event: AnActionEvent, manager: BookmarksManagerImpl): String? {
    val bookmark = (event.bookmarkNodes?.singleOrNull() as? BookmarkNode<*>)?.value
    return bookmark?.let { manager.getBookmarkId(it) } ?: event.getData(BookmarkReadingPanel.BOOKMARK_ID)
  }
  /** Attach actions to the native menus available on this host. */
  @JvmStatic fun installNativeMenus() {
    val actions = ActionManager.getInstance()
    val add = actions.getAction("Bookmarks.AddSourceResults") ?: return
    for (id in listOf("UML.DefaultGraphPopup", "UsageView.Popup", "HierarchyPopupMenu.Common")) {
      val group = actions.getAction(id) as? DefaultActionGroup ?: continue
      if (add !in group.getChildActionsOrStubs()) group.add(add)
    }
    val graph = actions.getAction("UML.DefaultGraphPopup") as? DefaultActionGroup ?: return
    for (id in listOf("Bookmarks.FindDiagramRequests", "Bookmarks.CollectDiagramObjects")) {
      val action = actions.getAction(id) ?: continue
      if (action !in graph.getChildActionsOrStubs()) graph.add(action)
    }
  }
  private fun available(bookmark: FileBookmark?, operation: BookmarkSourceNavigation.Operation): Boolean {
    val actions = ActionManager.getInstance()
    if (actions.getAction(operation.actionId) == null || operation.diagramProvider?.let { !BookmarkDiagramSupport.hasProvider(it) } == true) return false
    val file = bookmark?.file ?: return false
    return when (operation) {
      BookmarkSourceNavigation.Operation.DIAGRAM ->
        file.extension !in setOf("java", "kt") || actions.getAction("NewJavaDiagram") != null
      BookmarkSourceNavigation.Operation.SPRING_DIAGRAM ->
        file.extension in setOf("java", "kt", "xml")
      BookmarkSourceNavigation.Operation.MAVEN_DIAGRAM -> file.name == "pom.xml"
      else -> true
    }
  }
  @JvmStatic fun actions(): Array<AnAction> = BookmarkSourceNavigation.Operation.entries.map { operation ->
    object : DumbAwareAction(operation.label) {
      override fun getActionUpdateThread() = ActionUpdateThread.BGT
      override fun update(event: AnActionEvent) {
        val manager = event.bookmarksManager as? BookmarksManagerImpl
        val id = manager?.let { selectedId(event, it) }
        val bookmark = manager?.bookmarks?.firstOrNull { manager.getBookmarkId(it) == id }
        event.presentation.isEnabled = event.project?.let { !DumbService.isDumb(it) } == true &&
          manager?.isRestoringBookmarks() == false && bookmark is FileBookmark && bookmark.canNavigate() &&
          !bookmark.file.isDirectory && available(bookmark, operation)
        if (operation == BookmarkSourceNavigation.Operation.DIAGRAM) event.presentation.description = "需要宿主 IDEA 已启用对应语言的原生类图功能"
      }
      override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val manager = event.bookmarksManager as? BookmarksManagerImpl ?: return
        selectedId(event, manager)?.let { invoke(project, it, operation) }
      }
    }
  }.toTypedArray()

  @JvmStatic fun menu(project: Project, id: String?) = JMenu("源码分析").apply {
    isEnabled = id != null && !DumbService.isDumb(project)
    BookmarkSourceNavigation.Operation.entries.forEach { operation ->
      add(JMenuItem(operation.label).apply {
        val manager = BookmarksManager.getInstance(project) as? BookmarksManagerImpl
        val bookmark = manager?.bookmarks?.firstOrNull { manager.getBookmarkId(it) == id } as? FileBookmark
        isEnabled = bookmark != null && bookmark.canNavigate() && available(bookmark, operation)
        if (operation == BookmarkSourceNavigation.Operation.DIAGRAM) toolTipText = "需要宿主 IDEA 已启用对应语言的原生类图功能"
        addActionListener { if (id != null) invoke(project, id, operation) }
      })
    }
  }

  @JvmStatic fun invoke(project: Project, id: String, operation: BookmarkSourceNavigation.Operation) {
    val manager = BookmarksManager.getInstance(project) as? BookmarksManagerImpl ?: return
    if (DumbService.isDumb(project) || manager.isRestoringBookmarks()) {
      Messages.showInfoMessage(project, "索引或书签正在恢复，请稍后重试。", "源码分析"); return
    }
    val bookmark = manager.bookmarks.firstOrNull { manager.getBookmarkId(it) == id } as? FileBookmark
    if (bookmark == null || !available(bookmark, operation)) {
      Messages.showInfoMessage(project, "此书签或当前 IDEA 无法打开所选的原生分析。", "源码分析"); return
    }
    val action = ActionManager.getInstance().getAction(operation.actionId) ?: return
    val springSource = operation == BookmarkSourceNavigation.Operation.SPRING_DIAGRAM && bookmark.file.extension != "xml"
    if (operation.diagramProvider != null) {
      val element = if (springSource) BookmarkDiagramSupport.springSource(project, bookmark) else null
      if (!springSource || element != null) {
        val context = BookmarkSourceNavigation.fileContext(project, bookmark.file, element) ?: return
        ActionUtil.invokeAction(action, context, "Bookmarks.SourceAnalysis", null, null)
        return
      }
    }
    val symbols = try { BookmarkSourceNavigation.bookmarkSymbols(project, manager, id) }
    catch (_: com.intellij.openapi.project.IndexNotReadyException) {
      Messages.showInfoMessage(project, "IDEA 正在更新索引，请完成后重新分析。", "源码分析"); return
    }
    val revision = manager.stateModificationCount
    if (symbols.isEmpty()) {
      Messages.showInfoMessage(project, "该行没有可分析的源码符号，或对应原生功能未启用。请选择类、方法或具体使用位置。", "源码分析"); return
    }
    fun invoke(symbol: BookmarkSourceNavigation.Symbol) {
      val editor = symbol.context.getData(CommonDataKeys.EDITOR) ?: return
      if (editor.isDisposed || editor.document.modificationStamp != symbol.stamp || manager.isRestoringBookmarks() || revision != manager.stateModificationCount) {
        Messages.showInfoMessage(project, "源码或书签上下文已变化，请重新分析。", "源码分析"); return
      }
      editor.caretModel.moveToOffset(symbol.offset)
      ActionUtil.invokeAction(action, symbol.context, "Bookmarks.SourceAnalysis", null, null)
    }
    if (symbols.size == 1) invoke(symbols.single())
    else com.intellij.openapi.ui.popup.JBPopupFactory.getInstance().createPopupChooserBuilder(symbols)
      .setTitle("选择本行要分析的符号").setItemChosenCallback { invoke(it) }.createPopup().showInFocusCenter()
  }
}

class CollectBookmarkDiagramObjectsAction : DumbAwareAction("收录图中的数据库对象…") {
  override fun getActionUpdateThread() = ActionUpdateThread.BGT

  override fun update(event: AnActionEvent) {
    event.presentation.isEnabledAndVisible = event.project != null && BookmarkDiagramSupport.objectDiagram(event.dataContext) != null
  }

  override fun actionPerformed(event: AnActionEvent) {
    val project = event.project ?: return
    val manager = BookmarksManager.getInstance(project) as? BookmarksManagerImpl ?: return
    if (manager.isRestoringBookmarks()) return
    val support = BookmarkDiagramSupport.objectDiagram(event.dataContext) ?: return
    val objects = com.intellij.openapi.application.ReadAction.compute<List<BookmarkNativeObject>, RuntimeException> {
      support.selectedObjects(project, event.dataContext).orEmpty()
    }
    if (objects.isEmpty() || manager.groups.isEmpty()) {
      Messages.showInfoMessage(project, "请选择图上的数据库对象并准备一个目标分组。", "数据库 ER 图")
      return
    }
    BookmarkNativeObjectsDialog(project, manager, objects, null).show()
  }
}

class FindBookmarkDiagramRequestsAction : DumbAwareAction("查看服务关系的请求使用位置") {
  override fun getActionUpdateThread() = ActionUpdateThread.BGT

  override fun update(event: AnActionEvent) {
    event.presentation.isEnabledAndVisible = event.project != null && BookmarkDiagramSupport.servicesDiagram(event.dataContext) != null
  }

  override fun actionPerformed(event: AnActionEvent) {
    val project = event.project ?: return
    BookmarkDiagramSupport.servicesDiagram(event.dataContext)?.findServiceRequests(project, event.dataContext)
  }
}

class EditBookmarkRouteNoteAction : DumbAwareAction("编辑本站说明…") {
  override fun getActionUpdateThread() = ActionUpdateThread.BGT
  override fun update(event: AnActionEvent) {
    event.presentation.isEnabled = event.getData(BookmarkReadingPanel.PANEL) != null &&
      event.getData(BookmarkReadingPanel.BOOKMARK_ID) != null && (event.bookmarksManager as? BookmarksManagerImpl)?.isRestoringBookmarks() == false
  }
  override fun actionPerformed(event: AnActionEvent) { event.getData(BookmarkReadingPanel.PANEL)?.editCurrentNote() }
}

/** The same action is attached to the native Find and hierarchy result menus. */
class AddSourceResultsToBookmarksAction : DumbAwareAction("加入书签／阅读路线…") {
  override fun getActionUpdateThread() = ActionUpdateThread.BGT
  override fun update(event: AnActionEvent) {
    val project = event.project
    event.presentation.isEnabledAndVisible = project != null && !DumbService.isDumb(project) &&
      (BookmarksManager.getInstance(project) as? BookmarksManagerImpl)?.isRestoringBookmarks() == false &&
      (event.getData(com.intellij.usages.UsageView.USAGES_KEY) != null || event.getData(LangDataKeys.PSI_ELEMENT_ARRAY) != null ||
        event.getData(PlatformDataKeys.SELECTED_ITEMS) != null || event.getData(CommonDataKeys.NAVIGATABLE_ARRAY) != null ||
        event.getData(CommonDataKeys.PSI_ELEMENT) != null ||
        BookmarkDiagramSupport.hasDiagramContext(event.dataContext))
  }
  override fun actionPerformed(event: AnActionEvent) {
    val project = event.project ?: return
    val manager = BookmarksManager.getInstance(project) as? BookmarksManagerImpl ?: return
    try {
      com.intellij.psi.PsiDocumentManager.getInstance(project).commitAllDocuments()
      val result = com.intellij.openapi.application.ReadAction.compute<DiagramSourceSelection, RuntimeException> {
        BookmarkDiagramSupport.selectedSources(project, event.dataContext)
        ?: DiagramSourceSelection(BookmarkSourceNavigation.selected(project, event.dataContext), null)
      }
      if (result.selection.points.isEmpty()) {
        Messages.showInfoMessage(project, "请选择具体的本地源码结果；目录、分组及反编译库文件不能作为行书签加入。", "加入书签"); return
      }
      BookmarkSourceResultsDialog(project, manager, result.selection, result.groupId).show()
    } catch (_: com.intellij.openapi.project.IndexNotReadyException) {
      Messages.showInfoMessage(project, "IDEA 正在更新索引，请完成后重新选择查询结果。", "加入书签")
    } catch (error: IllegalArgumentException) { Messages.showErrorDialog(project, error.localizedMessage.orEmpty(), "加入书签") }
  }
}
