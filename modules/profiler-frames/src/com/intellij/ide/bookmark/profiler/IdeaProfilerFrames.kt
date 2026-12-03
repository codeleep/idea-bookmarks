package com.intellij.ide.bookmark.profiler

import com.intellij.ide.bookmark.BookmarkProfilerFrame
import com.intellij.ide.bookmark.BookmarkProfilerFrames
import com.intellij.ide.bookmark.ui.BookmarkWorkbenchFactory
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.fileTypes.INativeFileType
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.profiler.ProfilerDumpPanel
import com.intellij.profiler.api.BaseCallStackElement
import com.intellij.profiler.model.AllThreadsMerged
import com.intellij.profiler.model.CallTreeNode
import com.intellij.profiler.model.ThreadInfo
import com.intellij.profiler.ui.MainCallTreeDataComponent
import com.intellij.profiler.ui.flamegraph.FlameGraphPanel
import com.intellij.profiler.ui.threadview.ThreadList
import com.intellij.profiler.ultimate.model.BaseJavaMethodCall
import com.intellij.ui.ComponentUtil
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.tabs.impl.JBTabsImpl
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.Timer

private typealias StackNode = CallTreeNode<BaseCallStackElement>

class IdeaProfilerFrames : BookmarkProfilerFrames {
  private val pendingRestore = Key.create<Timer>("bookmarks.profilerFrameRestore")

  fun capture(project: Project): BookmarkProfilerFrame? {
    val dump = profilerWindow(project)?.contentManager?.selectedContent?.component as? ProfilerDumpPanel ?: return null
    val snapshot = dump.getSnapshotFile()?.let { LocalFileSystem.getInstance().findFileByIoFile(it) } ?: return null
    if (snapshot.fileType.name != "JFR") return null
    val panel = flamePanel(dump, showing = true) ?: return null
    val parent = generateSequence(panel.parent) { it.parent }.filterIsInstance<MainCallTreeDataComponent>().firstOrNull() ?: return null
    if (parent.isSubComponent || parent.isDiff) return null
    val node = panel.getSelectedNode()?.content ?: return null
    if (node.data?.call !is BaseJavaMethodCall) return null
    val thread = threadList(parent)?.list?.selectedValue?.threadInfo ?: AllThreadsMerged
    return BookmarkProfilerFrame().apply {
      url = snapshot.url
      snapshotSize = snapshot.length
      snapshotModified = snapshot.timeStamp
      metric = currentEvent(parent)
      this.thread = threadKey(thread)
      stack.addAll(signatures(node))
    }
  }

  override fun restore(project: Project, frame: BookmarkProfilerFrame) {
    project.getUserData(pendingRestore)?.stop()
    project.putUserData(pendingRestore, null)
    val snapshot = VirtualFileManager.getInstance().findFileByUrl(frame.url)
    if (snapshot == null || !snapshot.isValid) {
      Messages.showInfoMessage(project, "JFR 文件已移动或删除。请打开原录制的位置并重新收录帧。", "Profiler 栈帧")
      return
    }
    if (frame.snapshotSize >= 0 && (snapshot.length != frame.snapshotSize || snapshot.timeStamp != frame.snapshotModified)) {
      Messages.showInfoMessage(project, "JFR 文件已变化。请打开原录制并重新收录帧。", "Profiler 栈帧")
      return
    }
    val type = (snapshot.fileType as? INativeFileType)?.takeIf { it.name == "JFR" } ?: return
    if (findDump(project, snapshot) == null && !type.openFileInAssociatedApplication(project, snapshot)) {
      Messages.showInfoMessage(project, "IDEA 无法打开这份 JFR 快照。", "Profiler 栈帧")
      return
    }
    val deadline = System.nanoTime() + 25_000_000_000L
    var shown = false
    val timer = Timer(150) { event ->
      val running = event.source as Timer
      fun stop() {
        running.stop()
        project.putUserData(pendingRestore, null)
      }
      if (project.isDisposed) {
        stop()
        return@Timer
      }
      val dump = findDump(project, snapshot)
      if (dump != null) {
        if (!shown) {
          val window = profilerWindow(project)
          window?.show()
          window?.contentManager?.setSelectedContent(dump.content)
          shown = true
        }
        if (restoreInDump(dump, frame)) {
          stop()
          return@Timer
        }
      }
      if (System.nanoTime() >= deadline) {
        stop()
        Messages.showInfoMessage(project, "未在「${frame.metric}」的原线程和调用链中找到这帧。请展开所在分组后重试。", "Profiler 栈帧")
      }
    }
    project.putUserData(pendingRestore, timer)
    timer.start()
  }

  private fun restoreInDump(dump: ProfilerDumpPanel, frame: BookmarkProfilerFrame): Boolean {
    val main = components(dump, MainCallTreeDataComponent::class.java).firstOrNull { !it.isSubComponent && !it.isDiff } ?: return false
    val panel = showFlameGraph(main) ?: return false
    if (currentEvent(main) != frame.metric) {
      val event = eventCombo(main)
      val item = event?.let { combo -> (0 until combo.itemCount).firstOrNull { eventLabel(combo, it) == frame.metric } }
      if (item != null) event.selectedIndex = item
      return false
    }
    val threads = threadList(main)
    val currentThread = threads?.list?.selectedValue?.threadInfo ?: AllThreadsMerged
    if (threadKey(currentThread) != frame.thread) {
      val target = threads?.synchronizer?.uiThreads?.firstOrNull { threadKey(it.threadInfo) == frame.thread } ?: return false
      threads.synchronizer.select(target.threadInfo)
      return false
    }
    if (panel.model.isEmpty()) return false
    val root: StackNode = panel.model.getRoot() ?: return false
    var matches = listOf(root)
    val rootKey = root.data?.call?.let(::signature)
    val path = if (rootKey == null) frame.stack else {
      if (frame.stack.firstOrNull() != rootKey) return false
      frame.stack.drop(1)
    }
    for (element in path) {
      matches = matches.flatMap { it.children }.filter { it.data?.call?.let(::signature) == element }
      if (matches.isEmpty()) return false
    }
    val match = matches.singleOrNull() ?: return false
    val visible = panel.getNodeBounds(match) ?: return false
    panel.selectNode(visible, null)
    panel.focusAtSelected()
    return true
  }

  private fun showFlameGraph(main: MainCallTreeDataComponent): FlameGraphPanel<StackNode>? {
    flamePanel(main, showing = true)?.let { return it }
    for (tabs in components(main, JBTabsImpl::class.java)) {
      for (tab in tabs.tabs) {
        val flame = flamePanel(tab.component) ?: continue
        if (tabs.selectedInfo != tab) tabs.select(tab, true)
        return flame
      }
    }
    return null
  }

  private fun currentEvent(parent: MainCallTreeDataComponent) =
    eventCombo(parent)?.let { eventLabel(it, it.selectedIndex) }?.takeIf { it.isNotBlank() } ?: parent.metric.name

  private fun eventCombo(parent: MainCallTreeDataComponent): JComboBox<*>? =
    components(parent, JComboBox::class.java).firstOrNull { combo ->
      combo.itemCount > 0 && combo.getItemAt(0)?.javaClass?.name?.endsWith("MainCallTreeDataComponent\$EventState") == true
    }

  private fun eventLabel(combo: JComboBox<*>, index: Int): String {
    if (index !in 0 until combo.itemCount) return ""
    @Suppress("UNCHECKED_CAST")
    val input = combo as JComboBox<Any>
    val label = input.renderer?.getListCellRendererComponent(JList(), input.getItemAt(index), index, false, false)
    return when (label) {
      is SimpleColoredComponent -> label.getCharSequence(false).toString()
      is JLabel -> label.text.orEmpty()
      else -> ""
    }
  }

  @Suppress("UNCHECKED_CAST")
  private fun flamePanel(root: JComponent, showing: Boolean = false): FlameGraphPanel<StackNode>? =
    components(root, FlameGraphPanel::class.java).firstOrNull { !showing || it.isShowing } as? FlameGraphPanel<StackNode>

  private fun threadList(parent: MainCallTreeDataComponent): ThreadList? =
    components(parent, ThreadList::class.java).firstOrNull { it.synchronizer.uiThreads.isNotEmpty() }

  private fun threadKey(thread: ThreadInfo) = if (thread === AllThreadsMerged) "All threads" else "${thread.nativeId} · ${thread.name}"

  private fun signature(element: BaseCallStackElement) = when (element) {
    is BaseJavaMethodCall -> "${element.fullPackageName}.${element.className}#${element.methodName}${element.formalDescriptor}"
    else -> element.fullName()
  }

  private fun signatures(node: StackNode) =
    generateSequence(node) { it.parent }.mapNotNull { it.data?.call?.let(::signature) }.toList().asReversed()

  private fun findDump(project: Project, snapshot: VirtualFile): ProfilerDumpPanel? =
    profilerWindow(project)?.contentManager?.contents.orEmpty().asSequence().mapNotNull { it.component as? ProfilerDumpPanel }
      .firstOrNull { it.getSnapshotFile()?.toPath()?.toAbsolutePath()?.normalize() == snapshot.toNioPath().toAbsolutePath().normalize() }

  private fun profilerWindow(project: Project) = ToolWindowManager.getInstance(project).getToolWindow("Profiler")
  private fun <T : JComponent> components(root: JComponent, type: Class<T>): List<T> = ComponentUtil.findComponentsOfType(root, type)
}

class CaptureProfilerFrameAction : DumbAwareAction("关联到当前阅读站") {
  override fun getActionUpdateThread() = ActionUpdateThread.EDT

  override fun update(event: AnActionEvent) {
    val project = event.project
    event.presentation.isEnabledAndVisible = project != null &&
      BookmarkWorkbenchFactory.currentReader(project)?.canCaptureProfilerFrame() == true &&
      (BookmarkProfilerFrames.get() as? IdeaProfilerFrames)?.capture(project) != null
  }

  override fun actionPerformed(event: AnActionEvent) {
    val project = event.project ?: return
    val reader = BookmarkWorkbenchFactory.currentReader(project) ?: return
    val frame = (BookmarkProfilerFrames.get() as? IdeaProfilerFrames)?.capture(project) ?: return
    reader.captureProfilerFrame(frame)
  }
}
