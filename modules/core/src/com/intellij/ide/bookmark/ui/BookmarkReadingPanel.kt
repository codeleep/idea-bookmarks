package com.intellij.ide.bookmark.ui

import com.intellij.ide.bookmark.*
import com.intellij.openapi.Disposable
import com.intellij.ui.SearchTextField
import com.intellij.ui.DocumentAdapter
import javax.swing.event.DocumentEvent
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.INativeFileType
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.JBList
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.util.SingleAlarm
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.event.ActionEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.*

internal data class BookmarkChoice(val id: String, val label: String) { override fun toString(): String = label }

internal fun groupChoices(state: ManagerState): List<BookmarkChoice> {
  val groups = state.groups.associateBy { it.id }
  return state.groups.map { group ->
    val names = mutableListOf(group.name); var parent = group.parentId
    while (parent != null) { val node = groups.getValue(parent); names.add(node.name); parent = node.parentId }
    BookmarkChoice(group.id!!, names.asReversed().joinToString(" / "))
  }
}

/** Docked reader reuses the existing route IDs, custom order and progress. */
class BookmarkReadingPanel(private val project: Project, private val manager: BookmarksManagerImpl,
                            private val initialGroup: String?) : JPanel(BorderLayout()), Disposable, com.intellij.openapi.actionSystem.UiDataProvider {
  companion object {
    @JvmField val PANEL = com.intellij.openapi.actionSystem.DataKey.create<BookmarkReadingPanel>("bookmarks.readingPanel")
    @JvmField val BOOKMARK_ID = com.intellij.openapi.actionSystem.DataKey.create<String>("bookmarks.readingBookmarkId")
  }
  private val store = BookmarkWorkspaceStore.getInstance(project)
  private val groups = ComboBox<BookmarkChoice>()
  private val list = JBList<String>()
  private val description = markdownPane { id -> BookmarkNavigation.locate(project, manager, id) }
  private val search = SearchTextField(false)
  private val open = JButton("打开当前代码")
  private var impacts = emptyMap<String, BookmarkImpact.Entry>()
  private val progress = JLabel()
  private val toggle = JButton("标为已读")
  private val previous = JButton("上一站")
  private val next = JButton("下一站")
  private val reorder = JButton("调整顺序…")
  private val reset = JButton("重置进度…")
  private var state: ManagerState? = null
  private var revision = -1L
  private var contextEpoch = -1L
  private var route: BookmarkRoute? = null
  private var entries = emptyMap<String, BookmarkSearchIndex.Entry>()
  private var configuring = false
  private var diagram: RouteDiagramSession? = null
  private var diagramRequest = 0L
  private var followDiagram = true
  private var selectingFromDiagram = false
  private val alarm = SingleAlarm({ refresh() }, 100, this, ModalityState.any())

  override fun dispose() = closeDiagram()

  private fun closeDiagram() {
    diagramRequest++
    diagram?.let(Disposer::dispose)
    diagram = null
  }

  fun selectStation(id: String) {
    if (id !in route?.order.orEmpty() || list.selectedValue == id) return
    if ((0 until list.model.size).none { list.model.getElementAt(it) == id }) search.text = ""
    list.setSelectedValue(id, true)
  }

  fun openClassDiagram(fromThisStation: Boolean = false) {
    val snapshot = state ?: return
    val current = route ?: return
    val id = list.selectedValue ?: return
    if (DumbService.isDumb(project) || !save()) return
    val support = BookmarkDiagramSupport.classDiagram() ?: return
    val root = current.diagramRootId.takeUnless { fromThisStation || it.isBlank() } ?: id
    val ids = current.order.toHashSet()
    val bookmarks = manager.bookmarks.filterIsInstance<FileBookmark>().mapNotNull { bookmark ->
      manager.getBookmarkId(bookmark)?.takeIf { it in ids }?.let { it to bookmark }
    }.toMap()
    closeDiagram()
    val request = diagramRequest
    val epoch = contextEpoch
    val group = current.groupId
    fun isCurrent() = !project.isDisposed && request == diagramRequest && group == currentGroup() &&
      epoch == store.contextRevision() && revision == manager.stateModificationCount && !manager.isRestoringBookmarks()
    diagram = support.openClassDiagram(RouteDiagramRequest(project, this, group, root, id, followDiagram, bookmarks),
      opened = {
        if (isCurrent()) {
          val activeState = state ?: snapshot
          store.saveRouteDiagramRoot(activeState, epoch, group, root)
          route?.diagramRootId = root
        }
      },
      selected = { bookmarkId ->
        if (isCurrent() && bookmarkId in route?.order.orEmpty()) {
          selectingFromDiagram = true
          try {
            selectStation(bookmarkId)
            (parent as? JTabbedPane)?.selectedComponent = this
            ToolWindowManager.getInstance(project).getToolWindow(BookmarkWorkbenchFactory.ID)?.show()
          } finally {
            selectingFromDiagram = false
          }
        }
      })
  }

  override fun uiDataSnapshot(sink: com.intellij.openapi.actionSystem.DataSink) {
    sink[PANEL] = this
    sink[BOOKMARK_ID] = list.selectedValue
    sink[com.intellij.openapi.actionSystem.CommonDataKeys.PROJECT] = project
  }

  fun canCaptureProfilerFrame(): Boolean = list.selectedValue != null && route != null &&
    !manager.isRestoringBookmarks() && revision == manager.stateModificationCount && contextEpoch == store.contextRevision()

  fun captureProfilerFrame(frame: BookmarkProfilerFrame) {
    val snapshot = state ?: return
    val current = route ?: return
    val id = list.selectedValue ?: return
    check(canCaptureProfilerFrame()) { "阅读路线已变化，请重新选择站点" }
    store.addProfilerFrame(snapshot, contextEpoch, current.groupId, id, frame)
    refresh()
  }

  private fun openSpringRuntime(support: BookmarkSpringRuntime, bookmark: FileBookmark, selectContext: Boolean) {
    val current = route ?: return
    val id = list.selectedValue ?: return
    if (!save()) return
    val epoch = contextEpoch
    val previous = current.springTargets.firstOrNull { it.bookmarkId == id }.takeUnless { selectContext }
    support.open(project, bookmark, previous) { target ->
      val snapshot = state
      if (snapshot != null && currentGroup() == current.groupId && list.selectedValue == id && epoch == contextEpoch && save()) {
        store.rememberSpringTarget(snapshot, epoch, current.groupId, id, target)
        refresh()
      }
    }
  }

  fun editCurrentNote() {
    val snapshot = state; val group = currentGroup(); val id = list.selectedValue
    if (snapshot != null && group != null && id != null && save() &&
        BookmarkRouteNoteDialog(project, manager, snapshot, group, id).showAndGet()) refresh()
  }

  fun selectGroup(id: String?) {
    refresh()
    if (id != null) (0 until groups.itemCount).firstOrNull { groups.getItemAt(it).id == id }?.let { groups.selectedIndex = it }
  }

  fun updateImpacts(value: Map<String, BookmarkImpact.Entry>) { impacts = value; list.repaint() }

  private fun renderRoute() {
    val matching = state?.let { BookmarkSearchIndex.fromState(it, project.basePath).search(search.text).map { entry -> entry.id }.toSet() }.orEmpty()
    val ids = route?.order.orEmpty().filter { it in matching }
    list.setListData(ids.toTypedArray())
    if (ids.isNotEmpty()) list.selectedIndex = ids.indexOf(route?.currentId).coerceAtLeast(0)
  }

  private fun currentGroup() = (groups.selectedItem as? BookmarkChoice)?.id

  fun refresh() {
    if (manager.isRestoringBookmarks()) { closeDiagram(); progress.text = "书签正在恢复…"; open.setEnabled(false); return }
    val snapshot = try { manager.captureForExchange() } catch (error: Exception) {
      closeDiagram(); configuring = true; state = null; route = null; list.setListData(emptyArray()); configuring = false
      selectionChanged(); progress.text = "无法读取书签：${error.localizedMessage.orEmpty()}"; return
    }
    val selected = currentGroup() ?: initialGroup
    configuring = true
    val choices = groupChoices(snapshot)
    if ((0 until groups.itemCount).map { groups.getItemAt(it) } != choices) {
      groups.model = DefaultComboBoxModel(choices.toTypedArray())
      choices.indexOfFirst { it.id == selected }.takeIf { it >= 0 }?.let { groups.selectedIndex = it }
    }
    val epoch = store.contextRevision()
    if (route?.groupId != currentGroup() || contextEpoch != epoch) closeDiagram()
    state = snapshot; revision = manager.stateModificationCount; contextEpoch = epoch
    entries = BookmarkSearchIndex.fromState(snapshot, project.basePath).entries.associateBy { it.id }
    route = currentGroup()?.let { store.route(snapshot, it) }
    renderRoute()
    configuring = false; selectionChanged()
    list.emptyText.text = "该分组及其子分组没有书签"
  }

  private fun selectionChanged() {
    if (configuring) return
    val selected = list.selectedValue; val current = route
    if (current != null && selected != null) {
      current.currentId = selected
      if (save() && followDiagram && !selectingFromDiagram) diagram?.focus(selected, true)
    }
    val record = state?.bookmarks?.firstOrNull { it.id == selected }
    val note = current?.notes?.firstOrNull { it.bookmarkId == selected }?.markdown.orEmpty()
    description.text = MarkdownDescriptions.toHtml(buildString {
      append(record?.description.orEmpty())
      if (note.isNotEmpty()) append("\n\n---\n\n## 本站说明\n\n").append(note)
      val paths = current?.mavenPaths.orEmpty().filter { it.bookmarkId == selected }
      if (paths.isNotEmpty()) {
        append("\n\n## Maven 引入链\n")
        paths.forEach { path -> append("\n- ").append(path.coordinates.joinToString(" → ") { "`$it`" }) }
      }
    })
    description.caretPosition = 0
    val position = if (selected == null) -1 else current?.order?.indexOf(selected) ?: -1
    progress.text = "已读 ${current?.completed?.size ?: 0} / ${current?.order?.size ?: 0} · 第 ${if (position < 0) 0 else position + 1} 站"
    toggle.text = if (selected in current?.completed.orEmpty()) "标为未读" else "标为已读"
    toggle.isEnabled = selected != null; previous.isEnabled = list.selectedIndex > 0
    next.isEnabled = list.selectedIndex >= 0 && list.selectedIndex < list.model.size - 1
    reorder.isEnabled = search.text.isBlank() && (current?.order?.size ?: 0) > 1
    reset.isEnabled = current?.order?.isNotEmpty() == true
    open.setEnabled(selected != null && !manager.isRestoringBookmarks())
  }

  private fun save(): Boolean {
    val snapshot = state ?: return false; val current = route ?: return false
    if (manager.isRestoringBookmarks() || revision != manager.stateModificationCount || contextEpoch != store.contextRevision()) { alarm.cancelAndRequest(); return false }
    store.updateRouteProgress(snapshot, current, contextEpoch); return true
  }

  private fun step(delta: Int) {
    val to = list.selectedIndex + delta
    if (to !in 0 until list.model.size) return
    list.selectedIndex = to; openCurrent()
  }

  fun openCurrent() {
    val id = list.selectedValue ?: return
    if (!save()) return
    if (!BookmarkNavigation.locate(project, manager, id, currentGroup())) progress.text = "该书签无法跳转，请使用失效书签巡检；阅读进度已保留。"
  }

  internal fun toolWindowMenu() = JPopupMenu().apply {
    add(BookmarkWorkbenchUi.item(open)); add(BookmarkWorkbenchUi.item(reorder))
    add(com.intellij.ide.bookmark.actions.BookmarkSourceMenus.menu(project, list.selectedValue))
    val selectedBookmark = manager.bookmarks.firstOrNull { manager.getBookmarkId(it) == list.selectedValue }
    val databaseDiagram = selectedBookmark?.let(BookmarkDiagramSupport::objectDiagram)
    if (databaseDiagram != null) {
      add(JMenuItem("在原生数据库图中查看").apply {
        isEnabled = !manager.isRestoringBookmarks()
        addActionListener { if (save()) databaseDiagram.openObjectDiagram(project, selectedBookmark) }
      })
    }
    if (BookmarkDiagramSupport.classDiagram() != null) {
      val canOpen = list.selectedValue != null && !DumbService.isDumb(project) && !manager.isRestoringBookmarks()
      add(JMenuItem("在原生类图中查看").apply {
        isEnabled = canOpen
        addActionListener { openClassDiagram() }
      })
      if (route?.diagramRootId?.let { it.isNotBlank() && it != list.selectedValue } == true) {
        add(JMenuItem("以本站为根打开原生类图").apply {
          isEnabled = canOpen
          addActionListener { openClassDiagram(fromThisStation = true) }
        })
      }
      add(JMenuItem(if (followDiagram) "暂停类图跟随路线" else "恢复类图跟随路线").apply {
        isEnabled = diagram != null
        addActionListener {
          followDiagram = !followDiagram
          list.selectedValue?.let { diagram?.focus(it, followDiagram) }
        }
      })
    }
    val springRuntime = BookmarkSpringRuntime.get()
    if (springRuntime != null && selectedBookmark is FileBookmark && selectedBookmark.file.extension in setOf("java", "kt", "xml")) {
      add(JMenuItem("打开 Spring 运行时 Bean 图").apply {
        addActionListener { openSpringRuntime(springRuntime, selectedBookmark, false) }
      })
      if (route?.springTargets.orEmpty().any { it.bookmarkId == list.selectedValue }) {
        add(JMenuItem("选择 Spring 运行上下文…").apply {
          addActionListener { openSpringRuntime(springRuntime, selectedBookmark, true) }
        })
      }
    }
    val profiler = BookmarkProfilerFrames.get()
    val frames = route?.profilerFrames.orEmpty().filter { it.bookmarkId == list.selectedValue }
    if (profiler != null && frames.isNotEmpty()) {
      add(JMenuItem("恢复 Profiler 栈帧").apply {
        addActionListener {
          if (!save()) return@addActionListener
          if (frames.size == 1) profiler.restore(project, frames.single())
          else JBPopupFactory.getInstance().createPopupChooserBuilder(frames)
            .setTitle("选择要恢复的栈帧").setItemChosenCallback { profiler.restore(project, it) }
            .createPopup().showInFocusCenter()
        }
      })
    }
    if (FileTypeManager.getInstance().getFileTypeByExtension("jfr").name == "JFR") {
      add(JMenuItem("关联 Profiler 快照…").apply {
        isEnabled = list.selectedValue != null && !manager.isRestoringBookmarks()
        addActionListener { addProfilerSnapshots() }
      })
      val snapshots = route?.profilerSnapshots.orEmpty().filter { it.bookmarkId == list.selectedValue }
      if (snapshots.isNotEmpty()) add(JMenuItem("打开关联的 Profiler 快照").apply {
        addActionListener { openProfilerSnapshots(snapshots) }
      })
    }
    add(JMenuItem("编辑本站说明…").apply {
      isEnabled = list.selectedValue != null && !manager.isRestoringBookmarks()
      addActionListener { editCurrentNote() }
    })
    addSeparator()
    add(JMenuItem("查看变更影响").apply {
      isEnabled = list.selectedValue != null
      addActionListener { BookmarkWorkbenchFactory.open(project, 1, currentGroup(), list.selectedValue) }
    })
    add(JMenuItem("查看关联").apply {
      isEnabled = list.selectedValue != null
      addActionListener { BookmarkWorkbenchFactory.open(project, 2, currentGroup(), list.selectedValue) }
    })
    addSeparator(); add(BookmarkWorkbenchUi.item(reset))
  }

  private fun addProfilerSnapshots() {
    val current = route ?: return
    val station = list.selectedValue ?: return
    val epoch = contextEpoch
    val chooser = FileChooserDescriptorFactory.createMultipleFilesNoJarsDescriptor()
      .withTitle("选择 IDEA Profiler 的 JFR 快照")
      .withFileFilter { it.isInLocalFileSystem && it.fileType.name == "JFR" }
    val files = FileChooser.chooseFiles(chooser, this, project, null)
    if (files.isEmpty()) return
    if (epoch != contextEpoch || current.groupId != currentGroup() || !save()) {
      Messages.showInfoMessage(project, "阅读路线已变化，请重新选择快照。", "Profiler 快照")
      return
    }
    val snapshot = state ?: return
    store.addProfilerSnapshots(snapshot, epoch, current.groupId, station, files.map { it.url })
    refresh()
  }

  private fun openProfilerSnapshots(snapshots: List<BookmarkProfilerSnapshot>) {
    if (!save()) return
    val missing = snapshots.filter { evidence ->
      val file = VirtualFileManager.getInstance().findFileByUrl(evidence.url) ?: return@filter true
      val type = (file.fileType as? INativeFileType)?.takeIf { it.name == "JFR" } ?: return@filter true
      !type.openFileInAssociatedApplication(project, file)
    }
    if (missing.isNotEmpty()) Messages.showInfoMessage(project,
      "部分 JFR 文件无法打开。请检查本地文件并重新关联。", "Profiler 快照")
  }

  private fun createPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(8))).apply {
    minimumSize = Dimension(JBUI.scale(300), JBUI.scale(200))
    add(JPanel(BorderLayout(0, JBUI.scale(6))).apply {
      add(BookmarkWorkbenchUi.heading(groups, BookmarkWorkbenchUi.refreshButton { refresh() }), BorderLayout.NORTH)
      add(search, BorderLayout.SOUTH)
    }, BorderLayout.NORTH)
    add(JSplitPane(JSplitPane.VERTICAL_SPLIT, ScrollPaneFactory.createScrollPane(list), ScrollPaneFactory.createScrollPane(description)).apply { resizeWeight = 0.55 }, BorderLayout.CENTER)
    add(JPanel(BorderLayout()).apply {
      add(progress, BorderLayout.NORTH)
      add(BookmarkWorkbenchUi.actions(previous, next, toggle), BorderLayout.CENTER)
    }, BorderLayout.SOUTH)
  }

  init {
    list.selectionMode = ListSelectionModel.SINGLE_SELECTION
    list.cellRenderer = DefaultListCellRenderer().let { renderer -> ListCellRenderer { component, id, index, selected, focus ->
      val entry = entries[id]
      renderer.getListCellRendererComponent(component, "${(route?.order?.indexOf(id) ?: index) + 1}. ${if (id in route?.completed.orEmpty()) "✓" else "○"} ${entry?.location.orEmpty()}  ${entry?.snippet("").orEmpty()}${if (impacts[id]?.status in setOf(BookmarkImpact.Status.CHANGED, BookmarkImpact.Status.MOVED)) "  ⚠ 待复核" else ""}", index, selected, focus)
    } }
    list.addListSelectionListener { if (!it.valueIsAdjusting) selectionChanged() }
    list.addMouseListener(object : MouseAdapter() { override fun mouseClicked(event: MouseEvent) {
      val index = list.locationToIndex(event.point)
      if (event.button == MouseEvent.BUTTON1 && event.clickCount == 2 && index >= 0 && list.getCellBounds(index, index).contains(event.point)) openCurrent()
    } })
    groups.addActionListener { if (!configuring) refresh() }
    previous.addActionListener { step(-1) }; next.addActionListener { step(1) }
    reorder.addActionListener {
      val snapshot = state; val group = currentGroup()
      if (snapshot != null && group != null && save() &&
          BookmarkRouteOrderDialog(project, manager, snapshot, revision, group, list.selectedValue).showAndGet()) refresh()
    }
    reset.addActionListener {
      if (Messages.showYesNoDialog(project, "重置这条路线的已读标记并返回首站？阅读顺序会保留。", "重置阅读进度", null) == Messages.YES) {
        route?.let { it.completed.clear(); it.currentId = it.order.firstOrNull().orEmpty(); if (save()) refresh() }
      }
    }
    toggle.addActionListener {
      val id = list.selectedValue
      route?.let { if (id != null) { if (!it.completed.remove(id)) it.completed.add(id); if (save()) { list.repaint(); selectionChanged() } } }
    }
    listenToBookmarks(project, this) { alarm.cancelAndRequest() }
    open.addActionListener { openCurrent() }
    list.toolTipText = "双击或按 Enter 打开代码；在工具窗口右上角三个点菜单中调整阅读顺序"
    list.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke("ENTER"), "openBookmark")
    list.actionMap.put("openBookmark", object : AbstractAction() { override fun actionPerformed(event: ActionEvent) { openCurrent() } })
    search.toolTipText = "全文搜索这条路线中的书签"
    search.textEditor.document.addDocumentListener(object : DocumentAdapter() { override fun textChanged(event: DocumentEvent) { configuring = true; renderRoute(); configuring = false; selectionChanged() } })
    add(createPanel(), BorderLayout.CENTER); refresh()
  }
}
