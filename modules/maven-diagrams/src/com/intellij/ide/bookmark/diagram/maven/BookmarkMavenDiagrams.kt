package com.intellij.ide.bookmark.diagram.maven

import com.intellij.diagram.DiagramDataKeys
import com.intellij.diagram.util.DiagramSelectionService
import com.intellij.ide.bookmark.BookmarkMavenPath
import com.intellij.ide.bookmark.BookmarkSourceNavigation
import com.intellij.ide.bookmark.BookmarksManager
import com.intellij.ide.bookmark.BookmarksManagerImpl
import com.intellij.ide.bookmark.ui.BookmarkSourceResultsDialog
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiDocumentManager
import com.intellij.uml.maven.MavenElement
import com.intellij.util.concurrency.AppExecutorUtil
import org.jetbrains.idea.maven.dom.MavenDomUtil
import org.jetbrains.idea.maven.model.MavenArtifactNode
import org.jetbrains.idea.maven.project.MavenProject
import org.jetbrains.idea.maven.project.MavenProjectsManager

data class MavenPathChoice(val point: BookmarkSourceNavigation.Point, val evidence: BookmarkMavenPath) {
  override fun toString() = evidence.coordinates.joinToString(" → ")
}

object BookmarkMavenDiagrams {
  @JvmOverloads
  fun paths(project: Project, elements: List<MavenElement>, diagramRoot: MavenProject? = null): List<MavenPathChoice> =
    elements.flatMap { selected ->
      val artifact = selected.artifact ?: return@flatMap emptyList()
      // Reactor dependencies have their own MavenProject, while the declaring POM belongs to the diagram root.
      val root = diagramRoot ?: generateSequence(selected) { it.parent }.last().mavenProject
      val selectedCoordinate = coordinate(artifact)
      val paths = mutableListOf<List<MavenArtifactNode>>()
      val pending = ArrayDeque(root.dependencyTree.map { listOf(it) })
      while (pending.isNotEmpty()) {
        val path = pending.removeLast()
        val node = path.last()
        if (coordinate(node) == selectedCoordinate) paths.add(path)
        node.dependencies.forEach { pending.addLast(path + it) }
      }
      paths.mapNotNull { path ->
        val declaration = declaration(project, root, path.first()) ?: return@mapNotNull null
        val point = BookmarkSourceNavigation.declarations(project, listOf(declaration)).points.singleOrNull() ?: return@mapNotNull null
        val projectId = root.mavenId
        val chain = listOf("${projectId.groupId}:${projectId.artifactId}:${projectId.version}") + path.map(::coordinate)
        MavenPathChoice(point.copy(label = path.first().artifact.artifactId), BookmarkMavenPath().apply {
          pomUrl = root.file.url
          coordinates.addAll(chain)
        })
      }
    }.distinctBy { it.point.url to it.evidence.coordinates }.sortedBy { it.evidence.coordinates.size }

  private fun coordinate(node: MavenArtifactNode): String = with(node.artifact) {
    val kind = if (classifier.isNullOrEmpty()) type else "$type:$classifier"
    "$groupId:$artifactId:$kind:$version [${scope.orEmpty().ifBlank { "compile" }}]"
  }

  private fun declaration(project: Project, root: MavenProject, direct: MavenArtifactNode): PsiElement? {
    val manager = MavenProjectsManager.getInstance(project)
    val visited = mutableSetOf<MavenProject>()
    var pom: MavenProject? = root
    while (pom != null && visited.add(pom)) {
      val file = pom.file
      if (!file.isInLocalFileSystem || !ProjectFileIndex.getInstance(project).isInContent(file)) return null
      val model = MavenDomUtil.getMavenDomProjectModel(project, file) ?: return null
      val active = root.activatedProfilesIds.enabledProfiles
      val dependencies = model.dependencies.dependencies +
        model.profiles.profiles.filter { it.id.value in active }.flatMap { it.dependencies.dependencies }
      val artifact = direct.artifact
      val matches = dependencies.filter { dependency ->
        dependency.groupId.value == artifact.groupId && dependency.artifactId.value == artifact.artifactId &&
          (dependency.type.value ?: "jar") == artifact.type &&
          dependency.classifier.value.orEmpty() == artifact.classifier.orEmpty()
      }
      if (matches.isNotEmpty()) {
        val match = matches.singleOrNull() ?: matches.singleOrNull { dependency ->
          (dependency.scope.value ?: "compile") == (direct.originalScope ?: artifact.scope ?: "compile") &&
            dependency.version.value.let { it.isNullOrBlank() || it == direct.premanagedVersion || it == artifact.version }
        }
        return match?.artifactId?.xmlTag?.value?.textElements?.firstOrNull()
      }
      pom = pom.parentId?.let { manager.findProject(it) }
    }
    return null
  }

  fun jump(project: Project, choice: MavenPathChoice) {
    val point = choice.point
    if (!BookmarkSourceNavigation.current(project, listOf(point))) {
      Messages.showInfoMessage(project, "POM 已变化，请重新从依赖图选择。", "Maven 依赖声明")
      return
    }
    val file = VirtualFileManager.getInstance().findFileByUrl(point.url) ?: return
    OpenFileDescriptor(project, file, point.offset).navigate(true)
  }
}

abstract class MavenPathAction(private val title: String, private val preferDirectDeclaration: Boolean = false) : DumbAwareAction(title) {
  override fun getActionUpdateThread() = ActionUpdateThread.BGT

  override fun update(event: AnActionEvent) {
    val project = event.project
    event.presentation.isEnabledAndVisible = project != null && !DumbService.isDumb(project) &&
      event.getData(DiagramDataKeys.BUILDER)?.provider?.id == "MAVEN"
  }

  final override fun actionPerformed(event: AnActionEvent) {
    val project = event.project ?: return
    val builder = event.getData(DiagramDataKeys.BUILDER)?.takeIf { it.provider.id == "MAVEN" } ?: return
    val selection = DiagramSelectionService.getInstance().getSelectedNodes(builder).mapNotNull { it.identifyingElement as? MavenElement }
    if (selection.isEmpty()) {
      Messages.showInfoMessage(project, "请先在依赖图中选择依赖节点。", title)
      return
    }
    PsiDocumentManager.getInstance(project).commitAllDocuments()
    val diagramRoot = (builder.dataModel.originalElement as? MavenElement)?.mavenProject
    ReadAction.nonBlocking<List<MavenPathChoice>> { BookmarkMavenDiagrams.paths(project, selection, diagramRoot) }
      .inSmartMode(project).expireWith(project).expireWhen { Disposer.isDisposed(builder) }
      .finishOnUiThread(ModalityState.defaultModalityState()) { paths ->
        if (preferDirectDeclaration && selection.size == 1) {
          val direct = paths.singleOrNull { it.evidence.coordinates.size == 2 }
          if (direct != null) {
            usePath(project, direct)
            return@finishOnUiThread
          }
        }
        when (paths.size) {
          0 -> Messages.showInfoMessage(project, "没有找到可唯一定位的本地 POM 声明。请确认 Maven 导入和所选依赖的作用域。", title)
          1 -> usePath(project, paths.single())
          else -> JBPopupFactory.getInstance().createPopupChooserBuilder(paths).setTitle("选择 Maven 引入链")
            .setItemChosenCallback { usePath(project, it) }.createPopup().showInFocusCenter()
        }
      }.submit(AppExecutorUtil.getAppExecutorService())
  }

  protected abstract fun usePath(project: Project, choice: MavenPathChoice)
}

class JumpMavenDeclarationAction : MavenPathAction("打开 Maven 依赖声明", preferDirectDeclaration = true) {
  override fun usePath(project: Project, choice: MavenPathChoice) = BookmarkMavenDiagrams.jump(project, choice)
}

class CaptureMavenPathAction : MavenPathAction("保存 Maven 引入链…") {
  override fun usePath(project: Project, choice: MavenPathChoice) {
    val manager = BookmarksManager.getInstance(project) as? BookmarksManagerImpl ?: return
    if (manager.isRestoringBookmarks()) return
    BookmarkSourceResultsDialog(project, manager, BookmarkSourceNavigation.Selection(listOf(choice.point), 0),
                                mavenPath = choice.evidence).show()
  }
}
