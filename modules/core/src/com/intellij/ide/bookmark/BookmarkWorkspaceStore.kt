package com.intellij.ide.bookmark

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.project.Project
import com.intellij.util.xmlb.XmlSerializer
import com.intellij.util.xmlb.annotations.XCollection
import java.util.UUID

class BookmarkFilter {
  var query: String = ""
  var groupId: String = ""
  var directory: String = ""
  var currentFile: Boolean = false
  var description: String = "ANY"
  var health: String = "ANY"
  var kind: String = "ANY"
}

class BookmarkSavedView {
  var id: String = ""
  var name: String = ""
  var filter: BookmarkFilter = BookmarkFilter()
}

class BookmarkRoute {
  var groupId: String = ""
  var currentId: String = ""
  var diagramRootId: String = ""
  @get:XCollection val order: MutableList<String> = mutableListOf()
  @get:XCollection val completed: MutableList<String> = mutableListOf()
  @get:XCollection val notes: MutableList<BookmarkRouteNote> = mutableListOf()
  @get:XCollection val profilerSnapshots: MutableList<BookmarkProfilerSnapshot> = mutableListOf()
  @get:XCollection val profilerFrames: MutableList<BookmarkProfilerFrame> = mutableListOf()
  @get:XCollection val mavenPaths: MutableList<BookmarkMavenPath> = mutableListOf()
  @get:XCollection val springTargets: MutableList<BookmarkSpringRuntimeTarget> = mutableListOf()
}

class BookmarkProfilerSnapshot {
  var bookmarkId: String = ""
  var url: String = ""
}

class BookmarkRouteNote {
  var bookmarkId: String = ""
  var markdown: String = ""
}

class BookmarkReadingState {
  @get:XCollection val routes: MutableList<BookmarkRoute> = mutableListOf()
  @get:XCollection val reviews: MutableList<BookmarkReview> = mutableListOf()
  @get:XCollection val sources: MutableList<BookmarkSourceSnapshot> = mutableListOf()
}

class BookmarkReview {
  var bookmarkId: String = ""
  var url: String = ""
  var snapshotId: String = ""
  var descriptionHash: String = ""
}

class BookmarkSourceSnapshot {
  var id: String = ""
  var text: String = ""
}

class BookmarkWorkspaceData {
  var reading: BookmarkReadingState = BookmarkReadingState()
  @get:XCollection val views: MutableList<BookmarkSavedView> = mutableListOf()
}

/** Personal views live in workspace.xml; reading state is additionally carried by the original branch context. */
@Service(Service.Level.PROJECT)
@State(name = "BookmarksWorkspace", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class BookmarkWorkspaceStore(private val project: Project) : PersistentStateComponent<BookmarkWorkspaceData> {
  private var data = BookmarkWorkspaceData()
  private var reviewRevision = 0L
  private var contextRevision = 0L
  @Synchronized fun contextRevision(): Long = contextRevision
  @Synchronized override fun getState(): BookmarkWorkspaceData = copy(data)
  @Synchronized override fun loadState(state: BookmarkWorkspaceData) { data = copy(state); reviewRevision++; contextRevision++ }
  @Synchronized fun readingState(): BookmarkReadingState = copy(data.reading)
  @Synchronized fun restoreReading(state: BookmarkReadingState) { data.reading = copy(state); reviewRevision++; contextRevision++ }
  @Synchronized fun reviewRevision(): Long = reviewRevision

  @Synchronized fun markReviewed(state: ManagerState, captures: List<BookmarkImpact.Capture>, expectedRevision: Long) {
    check(reviewRevision == expectedRevision) { "分支或复核基线已变化，请刷新后重试" }
    val manager = BookmarksManager.getInstance(project) as? BookmarksManagerImpl ?: error("书签服务不可用")
    check(!manager.isRestoringBookmarks() && BookmarkExchange.toJson(manager.captureForExchange(), null) == BookmarkExchange.toJson(state, null)) { "书签上下文已变化，请重新复核" }
    check(com.intellij.openapi.application.ReadAction.compute<Boolean, RuntimeException> { BookmarkImpact.stillCurrent(project, captures) }) { "源码已变化，请重新查看差异" }
    val records = state.bookmarks.associateBy { it.id }
    require(captures.isNotEmpty() && captures.map { it.bookmarkId }.distinct().size == captures.size) { "请选择需要复核的书签" }
    val updated = copy(data.reading)
    captures.forEach { capture ->
      require(capture.bookmarkId in records && capture.text.length <= BookmarkImpact.MAX_FILE_CHARS) { "书签不存在或文件过大" }
      updated.reviews.removeIf { it.bookmarkId == capture.bookmarkId }
      updated.reviews.add(BookmarkReview().also {
        it.bookmarkId = capture.bookmarkId; it.url = capture.url; it.snapshotId = capture.hash
        it.descriptionHash = BookmarkImpact.hash(records.getValue(capture.bookmarkId).description.orEmpty())
      })
      if (updated.sources.none { it.id == capture.hash }) updated.sources.add(BookmarkSourceSnapshot().also { it.id = capture.hash; it.text = capture.text })
    }
    updated.reviews.removeIf { it.bookmarkId !in records }
    val hashes = updated.reviews.map { it.snapshotId }.toSet()
    updated.sources.removeIf { it.id !in hashes }
    require(updated.sources.sumOf { it.text.length.toLong() } <= BookmarkImpact.MAX_TOTAL_CHARS) { "复核快照容量已满，请先清除不再需要的基线" }
    data.reading = updated; reviewRevision++
  }

  @Synchronized fun clearReviews(ids: Set<String>, expectedRevision: Long) {
    check(reviewRevision == expectedRevision) { "分支或复核基线已变化，请刷新后重试" }
    data.reading.reviews.removeIf { it.bookmarkId in ids }
    val hashes = data.reading.reviews.map { it.snapshotId }.toSet()
    data.reading.sources.removeIf { it.id !in hashes }; reviewRevision++
  }
  @Synchronized fun views(): List<BookmarkSavedView> = data.views.map(::copy)

  @Synchronized fun saveView(name: String, filter: BookmarkFilter): BookmarkSavedView {
    val title = name.trim(); require(title.isNotEmpty()) { "视图名称不能为空" }
    require(data.views.none { it.name == title }) { "同名视图已存在，请删除后重新保存" }
    return BookmarkSavedView().also {
      it.id = UUID.randomUUID().toString(); it.name = title; it.filter = copy(filter)
      data.views.add(copy(it))
    }
  }
  @Synchronized fun removeView(id: String) { data.views.removeIf { it.id == id } }

  @Synchronized fun route(state: ManagerState, groupId: String): BookmarkRoute {
    val ids = routeIds(state, groupId)
    val route = data.reading.routes.firstOrNull { it.groupId == groupId } ?: BookmarkRoute().also {
      it.groupId = groupId; data.reading.routes.add(it)
    }
    val order = route.order.distinct().filter { it in ids }
    val completed = route.completed.distinct().filter { it in ids }
    route.order.clear(); route.order.addAll(order); ids.forEach { if (it !in route.order) route.order.add(it) }
    route.completed.clear(); route.completed.addAll(completed)
    val notes = route.notes.filter { it.bookmarkId in ids }.distinctBy { it.bookmarkId }
    route.notes.clear(); route.notes.addAll(notes)
    route.profilerSnapshots.removeIf { it.bookmarkId !in ids }
    route.profilerFrames.removeIf { it.bookmarkId !in ids }
    route.mavenPaths.removeIf { it.bookmarkId !in ids }
    route.springTargets.removeIf { it.bookmarkId !in ids }
    if (route.currentId !in ids) route.currentId = route.order.firstOrNull().orEmpty()
    if (route.diagramRootId !in ids) route.diagramRootId = ""
    return copy(route)
  }

  @Synchronized fun updateRoute(state: ManagerState, proposed: BookmarkRoute) {
    val ids = routeIds(state, proposed.groupId)
    require(proposed.order.size == ids.size && proposed.order.toSet() == ids.toSet()) { "路线已变化，请刷新后重试" }
    require(proposed.completed.distinct().size == proposed.completed.size && proposed.completed.all { it in ids }) { "阅读进度引用了无效书签" }
    require(proposed.currentId.isEmpty() || proposed.currentId in ids) { "当前阅读位置无效" }
    require(proposed.diagramRootId.isEmpty() || proposed.diagramRootId in ids) { "类图根书签已移出路线" }
    require(proposed.notes.map { it.bookmarkId }.distinct().size == proposed.notes.size &&
      proposed.notes.all { it.bookmarkId in ids && it.markdown.length <= 50000 }) { "本站说明引用无效书签或超过 50000 字符" }
    require(proposed.profilerSnapshots.all { it.bookmarkId in ids && it.url.startsWith("file://") } &&
      proposed.profilerSnapshots.distinctBy { it.bookmarkId to it.url }.size == proposed.profilerSnapshots.size) {
      "Profiler 快照引用了无效站点或文件"
    }
    data.reading.routes.removeIf { it.groupId == proposed.groupId }
    data.reading.routes.add(copy(proposed))
  }

  /** Order edits preserve the latest progress, even if it changed while the dialog was open. */
  @Synchronized fun reorderRoute(state: ManagerState, groupId: String, order: List<String>) {
    val ids = routeIds(state, groupId)
    require(order.size == ids.size && order.toSet() == ids.toSet()) { "路线已变化，请重新调整顺序" }
    val current = route(state, groupId)
    current.order.clear(); current.order.addAll(order)
    updateRoute(state, current)
  }

  @Synchronized fun updateRouteProgress(state: ManagerState, proposed: BookmarkRoute, epoch: Long) {
    check(epoch == contextRevision) { "阅读分支已变化，请刷新后重试" }
    val updated = copy(proposed)
    val latest = route(state, proposed.groupId)
    updated.diagramRootId = latest.diagramRootId
    updated.notes.clear(); updated.notes.addAll(latest.notes)
    updated.profilerSnapshots.clear(); updated.profilerSnapshots.addAll(latest.profilerSnapshots)
    updated.profilerFrames.clear(); updated.profilerFrames.addAll(latest.profilerFrames)
    updated.mavenPaths.clear(); updated.mavenPaths.addAll(latest.mavenPaths)
    updated.springTargets.clear(); updated.springTargets.addAll(latest.springTargets)
    updated.order.clear(); updated.order.addAll(latest.order)
    updateRoute(state, updated)
  }

  @Synchronized fun saveRouteDiagramRoot(state: ManagerState, epoch: Long, groupId: String, id: String) {
    check(epoch == contextRevision) { "阅读分支已变化，请重新打开类图" }
    val current = route(state, groupId)
    require(id in current.order) { "类图根书签已移出路线" }
    current.diagramRootId = id
    updateRoute(state, current)
  }

  @Synchronized fun addProfilerSnapshots(state: ManagerState, epoch: Long, groupId: String, id: String, urls: List<String>) {
    check(epoch == contextRevision) { "阅读分支已变化，请重新选择快照" }
    val current = route(state, groupId)
    require(id in current.order) { "快照所属站点已移除" }
    val existing = current.profilerSnapshots.filter { it.bookmarkId == id }.mapTo(hashSetOf()) { it.url }
    urls.filter(existing::add).mapTo(current.profilerSnapshots) { url ->
      BookmarkProfilerSnapshot().also { it.bookmarkId = id; it.url = url }
    }
    updateRoute(state, current)
  }

  @Synchronized fun addMavenPath(state: ManagerState, epoch: Long, groupId: String, id: String, evidence: BookmarkMavenPath) {
    check(epoch == contextRevision) { "阅读分支已变化，请重新收录依赖路径" }
    val current = route(state, groupId)
    require(id in current.order && evidence.pomUrl.startsWith("file://") && evidence.coordinates.size >= 2) { "依赖声明或路径已变化" }
    if (current.mavenPaths.none { it.bookmarkId == id && it.pomUrl == evidence.pomUrl && it.coordinates == evidence.coordinates }) {
      current.mavenPaths.add(copy(evidence).also { it.bookmarkId = id })
      updateRoute(state, current)
    }
  }

  @Synchronized fun addProfilerFrame(state: ManagerState, epoch: Long, groupId: String, id: String, frame: BookmarkProfilerFrame) {
    check(epoch == contextRevision) { "阅读分支已变化，请重新收录栈帧" }
    val current = route(state, groupId)
    require(id in current.order && frame.url.startsWith("file://") && frame.metric.isNotBlank() && frame.stack.isNotEmpty()) {
      "栈帧或所属站点无法定位"
    }
    val index = current.profilerFrames.indexOfFirst {
      it.bookmarkId == id && it.url == frame.url && it.metric == frame.metric && it.thread == frame.thread && it.stack == frame.stack
    }
    val previous = current.profilerFrames.getOrNull(index)
    if (previous != null && previous.snapshotSize == frame.snapshotSize && previous.snapshotModified == frame.snapshotModified) return
    val saved = copy(frame).also { it.bookmarkId = id }
    if (index < 0) current.profilerFrames.add(saved) else current.profilerFrames[index] = saved
    if (current.profilerSnapshots.none { it.bookmarkId == id && it.url == frame.url }) {
      current.profilerSnapshots.add(BookmarkProfilerSnapshot().also { it.bookmarkId = id; it.url = frame.url })
    }
    updateRoute(state, current)
  }

  @Synchronized fun rememberSpringTarget(state: ManagerState, epoch: Long, groupId: String, id: String, target: BookmarkSpringRuntimeTarget) {
    check(epoch == contextRevision) { "阅读分支已变化，请重新选择运行上下文" }
    val current = route(state, groupId)
    require(id in current.order && target.configuration.isNotBlank() && target.context.isNotBlank()) { "运行上下文或所属站点无法定位" }
    current.springTargets.removeIf { it.bookmarkId == id }
    current.springTargets.add(copy(target).also { it.bookmarkId = id })
    updateRoute(state, current)
  }

  /** Save only this step; concurrent progress and other route notes remain current. */
  @Synchronized fun saveRouteNote(state: ManagerState, epoch: Long, groupId: String, id: String, before: String, markdown: String) {
    val manager = BookmarksManager.getInstance(project) as? BookmarksManagerImpl ?: error("书签服务不可用")
    check(epoch == contextRevision && !manager.isRestoringBookmarks() &&
      BookmarkExchange.toJson(manager.captureForExchange(), null) == BookmarkExchange.toJson(state, null)) { "书签或分支已变化，请重新编辑本站说明" }
    val current = route(state, groupId)
    require(id in current.order && markdown.length <= 50000) { "本站书签已移除或说明超过 50000 字符" }
    check(current.notes.firstOrNull { it.bookmarkId == id }?.markdown.orEmpty() == before) { "本站说明已被其他窗口修改，请重新打开" }
    current.notes.removeIf { it.bookmarkId == id }
    if (markdown.isNotEmpty()) current.notes.add(BookmarkRouteNote().also { it.bookmarkId = id; it.markdown = markdown })
    updateRoute(state, current)
  }

  companion object {
    @JvmStatic fun getInstance(project: Project): BookmarkWorkspaceStore = project.getService(BookmarkWorkspaceStore::class.java)
    @JvmStatic fun <T : Any> copy(value: T): T = XmlSerializer.deserialize(XmlSerializer.serialize(value), value.javaClass)

    /** Preorder of the selected group and descendants, canonical IDs appear only once. */
    @JvmStatic fun routeIds(state: ManagerState, groupId: String): List<String> {
      require(state.groups.any { it.id == groupId }) { "当前分支没有该分组" }
      val ids = linkedSetOf<String>()
      fun visit(id: String) {
        ids.addAll(state.groups.single { it.id == id }.bookmarkIds)
        state.groups.filter { it.parentId == id }.forEach { visit(it.id!!) }
      }
      visit(groupId); return ids.toList()
    }
  }
}
