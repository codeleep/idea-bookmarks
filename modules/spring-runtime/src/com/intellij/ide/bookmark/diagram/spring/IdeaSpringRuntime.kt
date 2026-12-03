package com.intellij.ide.bookmark.diagram.spring

import com.intellij.execution.RunManager
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.process.ProcessAdapter
import com.intellij.execution.process.ProcessEvent
import com.intellij.ide.bookmark.BookmarkSpringRuntime
import com.intellij.ide.bookmark.BookmarkSpringRuntimeTarget
import com.intellij.ide.bookmark.FileBookmark
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.spring.boot.run.SpringBootApplicationRunConfigurationBase
import com.intellij.spring.boot.run.api.lifecycle.SpringBootApplicationInfo
import com.intellij.spring.boot.run.api.lifecycle.SpringBootApplicationLifecycleManager
import com.intellij.spring.boot.run.lifecycle.beans.BeansEndpoint
import com.intellij.spring.boot.run.lifecycle.beans.model.LiveBean
import com.intellij.spring.boot.run.lifecycle.beans.tab.LiveBeansPanelContent
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.Action
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JPanel

class IdeaSpringRuntime : BookmarkSpringRuntime {
  fun contexts(project: Project, bookmark: FileBookmark): List<RuntimeChoice> {
    val module = ProjectFileIndex.getInstance(project).getModuleForFile(bookmark.file) ?: return emptyList()
    val manager = SpringBootApplicationLifecycleManager.getInstance(project)
    return manager.springBootApplicationInfos.flatMap { info ->
      val profile = info.runProfile as? RunConfiguration ?: return@flatMap emptyList()
      val configuration = profile as? SpringBootApplicationRunConfigurationBase ?: return@flatMap emptyList()
      if (info.processHandler.isProcessTerminating || info.processHandler.isProcessTerminated ||
          module != info.module && module !in info.dependencies) return@flatMap emptyList()
      val settings = RunManager.getInstance(project).findSettings(profile)
      val id = settings?.uniqueID ?: return@flatMap emptyList()
      info.getEndpointData(BeansEndpoint.getInstance()).value?.contexts.orEmpty().map { context ->
        RuntimeChoice(info, configuration, id, settings.name, context.getName())
      }
    }
  }

  override fun open(project: Project, bookmark: FileBookmark, previous: BookmarkSpringRuntimeTarget?,
                    remember: (BookmarkSpringRuntimeTarget) -> Unit) {
    val graph = LiveBeansPanelContent.EP_NAME.extensionList.firstOrNull() ?: return
    val contexts = contexts(project, bookmark).filter {
      previous == null || previous.configuration == it.id && previous.context == it.context
    }
    fun show(choice: RuntimeChoice) {
      if (choice.info.processHandler.isProcessTerminating || choice.info.processHandler.isProcessTerminated) {
        Messages.showInfoMessage(project, "所选 Spring 运行会话已结束。", "Spring 运行时 Bean 图")
        return
      }
      RuntimeBeansDialog(project, choice, graph).show()
      remember(BookmarkSpringRuntimeTarget().apply {
        configuration = choice.id
        context = choice.context
      })
    }
    when (contexts.size) {
      0 -> Messages.showInfoMessage(project, if (previous == null)
        "还没有该模块可读取 Bean 数据的 Spring Boot 运行会话。请在 IDEA 启动应用并等待 Beans 数据就绪。"
      else "上次选择的 Spring 运行上下文当前不可用。可启动原配置，或在阅读工作台重新选择运行上下文。", "Spring 运行时 Bean 图")
      1 -> show(contexts.single())
      else -> JBPopupFactory.getInstance().createPopupChooserBuilder(contexts).setTitle("选择 Spring 运行上下文")
        .setItemChosenCallback { show(it) }.createPopup().showInFocusCenter()
    }
  }
}

data class RuntimeChoice(val info: SpringBootApplicationInfo, val configuration: SpringBootApplicationRunConfigurationBase,
                         val id: String, val name: String, val context: String) {
  override fun toString() = "$name · $context"
}

private class RuntimeBeansDialog(project: Project, private val choice: RuntimeChoice, graph: LiveBeansPanelContent) : DialogWrapper(project, false) {
  private val holder = UserDataHolderBase()
  private val endpoint = choice.info.getEndpointData(BeansEndpoint.getInstance())
  private val process = choice.info.processHandler
  private fun beans(): List<LiveBean> =
    endpoint.value?.contexts?.firstOrNull { it.getName() == choice.context }?.getBeans()?.toList().orEmpty()

  private val projectBeans = ReadAction.compute<List<LiveBean>, RuntimeException> {
    val fileIndex = ProjectFileIndex.getInstance(project)
    beans().filter { bean ->
      val file = bean.findBeanClass(project, choice.configuration.searchScope)?.navigationElement?.containingFile?.virtualFile
      file != null && fileIndex.isInSourceContent(file)
    }
  }
  @Volatile private var includeFramework = projectBeans.isEmpty()
  private val showAll = JCheckBox("显示全部 Bean", includeFramework)
  private val canvas = graph.createComponent(project, holder, disposable, {
    if (includeFramework) beans() else projectBeans
  }, choice.configuration, true)

  private val component = JPanel(BorderLayout()).apply {
    val toolbar = ActionManager.getInstance().createActionToolbar("Bookmarks.SpringRuntime", graph.createToolbarActions(holder), true)
    toolbar.targetComponent = canvas
    val controls = JPanel(BorderLayout()).apply {
      add(toolbar.component, BorderLayout.WEST)
      if (projectBeans.isNotEmpty() && projectBeans.size < beans().size) add(showAll, BorderLayout.EAST)
    }
    showAll.addActionListener {
      includeFramework = showAll.isSelected
      graph.update(holder)
    }
    add(controls, BorderLayout.NORTH)
    add(canvas, BorderLayout.CENTER)
    preferredSize = Dimension(900, 620)
  }

  init {
    title = "Spring 运行时 Bean 图 · $choice"
    setModal(false)
    init()
    graph.update(holder)
    val listener = object : ProcessAdapter() {
      override fun processTerminated(event: ProcessEvent) {
        ApplicationManager.getApplication().invokeLater {
          if (!isDisposed) close(CANCEL_EXIT_CODE)
        }
      }
    }
    process.addProcessListener(listener)
    Disposer.register(disposable) { process.removeProcessListener(listener) }
  }

  override fun createCenterPanel(): JComponent = component
  override fun createActions(): Array<Action> = arrayOf(okAction.apply { putValue(Action.NAME, "关闭") })
}
