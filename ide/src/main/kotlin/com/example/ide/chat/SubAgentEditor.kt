package com.example.ide.chat

import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import java.beans.PropertyChangeListener
import java.util.concurrent.ConcurrentHashMap
import javax.swing.JComponent

/**
 * 子代理会话在编辑区的载体。
 *
 * 用一个 `LightVirtualFile` 而不是真文件：会话内容是 jsonl + Compose 界面，落盘格式由
 * [SubAgentTranscriptStore] 管，编辑器里打开的应当是「会话」而不是那串记录。
 * 文件类型取纯文本，避免 IDE 给它套上不存在的语法高亮与保存逻辑。
 *
 * 文件名就是标签页标题：`code-explorer-1a2b3c.praxis`，与主对话里的胶囊同一套角色名。
 */
internal class SubAgentVirtualFile(
    /** 会话 id：派发那一次的工具调用 callId（卡片、胶囊、落盘文件共用这条 id）。 */
    val transcriptId: String,
    fileName: String,
    /**
     * 派发参数里带的类型（`explorer` / `executor`）。
     *
     * 自动打开发生在 header 落盘之前，那一刻只有这个提示可用；窗口靠它先把角色名、
     * 空态文案说对，不至于一打开就看到「没有找到会话记录」。
     */
    val typeHint: String? = null,
) : LightVirtualFile(fileName, PlainTextFileType.INSTANCE, "")

/**
 * 把 [SubAgentVirtualFile] 交给 [SubAgentFileEditor]。
 *
 * 用 `HIDE_DEFAULT_EDITOR`：这个虚拟文件没有真实内容，不该再并排一个空白文本编辑器。
 * 这个策略要求 Provider 是 [DumbAware]：索引重建期间它也会被问到「谁来开这个文件」，
 * 不标就会报一条 SEVERE（`HIDE_DEFAULT_EDITOR is supported only for DumbAware providers`），
 * 插件被点名。这里的确不碰索引：accept 只看虚拟文件类型，createEditor 建的是 Compose 面板，
 * 内容来自 [SubAgentTranscriptStore] 的落盘记录。
 */
class SubAgentEditorProvider : FileEditorProvider, DumbAware {

    override fun accept(project: Project, file: VirtualFile): Boolean = file is SubAgentVirtualFile

    override fun createEditor(project: Project, file: VirtualFile): FileEditor =
        SubAgentFileEditor(project, file as SubAgentVirtualFile)

    override fun getEditorTypeId(): String = "praxis.subagent.session"

    override fun getPolicy(): FileEditorPolicy = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/**
 * 编辑区里的子代理会话页。
 *
 * 面板自己订阅 [SubAgentSessionService] 的事件，编辑器只管生命周期：
 * 打开时建组合，关闭时断开订阅并释放 Compose 组合（否则每开关一次都留一份渲染）。
 */
private class SubAgentFileEditor(
    project: Project,
    private val file: SubAgentVirtualFile,
) : FileEditor {

    private val panel = SubAgentChatPanel(project, file.transcriptId, file.typeHint)

    // FileEditor 继承 UserDataHolder：编辑器页没有需要挂载的数据，用空实现顶住接口。
    private val userData = UserDataHolderBase()

    override fun <T : Any> getUserData(key: Key<T>): T? = userData.getUserData(key)

    override fun <T : Any> putUserData(key: Key<T>, value: T?) = userData.putUserData(key, value)

    override fun getComponent(): JComponent = panel.component

    override fun getName(): String = "子代理会话"

    override fun setState(state: FileEditorState) = Unit

    override fun isModified(): Boolean = false

    override fun isValid(): Boolean = true

    override fun getFile(): VirtualFile = file

    override fun getPreferredFocusedComponent(): JComponent? = panel.focusTarget

    override fun addPropertyChangeListener(listener: PropertyChangeListener) = Unit

    override fun removePropertyChangeListener(listener: PropertyChangeListener) = Unit

    override fun dispose() = panel.dispose()
}

/**
 * 打开子代理会话的入口：派发开始时（自动）、卡片、胶囊都走这里。
 *
 * 按会话 id 缓存虚拟文件：同一个子代理点两次应该回到同一个标签页，而不是再开一页。
 * [type] 只是命名提示：自动打开时 header 还没落盘，先从派发参数里拿类型，
 * 否则标签页会挂着兜底的 `code-subagent`，一辈子改不回来（虚拟文件名建好后不再变）。
 */
object SubAgentTranscriptOpener {

    private val files = ConcurrentHashMap<String, SubAgentVirtualFile>()

    /**
     * 用户自己点开过的会话：这些页面不再由「派发结束」替他收走。
     *
     * 派发开始时窗口是替用户自动开的（见 `ChatTurns` 的 ToolCallStarted），跑完就该让位给
     * 主对话的胶囊。但用户主动点胶囊/卡片打开的那一页，他是为了读过程与结论——
     * 结论正好在收尾那一刻落下来，此时把标签页抽走等于让他再看一遍。标记一旦落下就长期有效：
     * 同一次会话的后续派发也不会再自动收走它。
     */
    private val userOpened = ConcurrentHashMap.newKeySet<String>()

    fun open(
        project: Project,
        transcriptId: String,
        type: String? = null,
        auto: Boolean = false,
        /**
         * 是否把焦点切到这一页。
         *
         * 派发（用户刚发起的一次显式动作）默认抢焦点；Plan 模式的执行节点每一步会自动开一页，
         * 抢焦点会不停把用户从主对话里拽走，那种场景传 false：页签照开，但留在后台。
         */
        focus: Boolean = true,
    ) {
        if (transcriptId.isBlank()) return
        // 手动打开（卡片、胶囊、历史）一律记账；只有自动打开的那一页才允许被 close 收走。
        if (!auto) userOpened += transcriptId
        // 关过一次再打开要拿回同一页：虚拟文件在关闭时可能已被 IDE 作废，
        // 那种情况只能同 id 重建一个——文件名一样，用户看到的还是那一页。
        val cached = files[transcriptId]
        val file = if (cached != null && cached.isValid) {
            cached
        } else {
            SubAgentVirtualFile(transcriptId, tabNameOf(project, transcriptId, type), type?.takeIf { it.isNotBlank() })
                .also { files[transcriptId] = it }
        }
        FileEditorManager.getInstance(project).openFile(file, focus)
    }

    /**
     * 收走某个子代理的标签页：派发结束时自动调用（窗口只在跑的时候占着编辑区）。
     *
     * 只关「替用户自动打开」的那一页：用户自己点开过的会话不在这里收，他多半正读着那段过程与结论
     * （见 [userOpened]）。只关编辑器，不摘缓存里的虚拟文件：胶囊、工具卡再点一次要回到同一个会话页，
     * 而不是新开一个空窗口。必须从 EDT 调——关标签页是纯 UI 动作。
     */
    fun close(project: Project, transcriptId: String) {
        if (transcriptId in userOpened) return
        val file = files[transcriptId] ?: return
        val manager = FileEditorManager.getInstance(project)
        if (!manager.isFileOpen(file)) return
        manager.closeFile(file)
    }

    /**
     * 标签页标题：`code-<角色>-<id 短码>.praxis`，如 `code-explorer-b39dac.praxis`。
     *
     * 角色取落盘的类型（自动打开时还没落盘，先用派发参数）；短码取 id 第一个 `_` 之后的前 6 位
     * ——工具调用 id 是 `call_xxx` 形式，直接取前 6 位得到的是一模一样的 `call_b`，等于没区分。
     */
    private fun tabNameOf(project: Project, transcriptId: String, type: String?): String {
        val stored = runCatching { SubAgentSessionService.getInstance(project).meta(transcriptId) }.getOrNull()
        val role = stored?.type?.takeIf { it.isNotBlank() }
            ?: type?.takeIf { it.isNotBlank() }
            ?: "subagent"
        return "code-$role-${shortId(transcriptId)}.praxis"
    }

    /** 会话 id 里真正能区分两次派发的那 6 位。 */
    private fun shortId(transcriptId: String): String {
        val tail = transcriptId.substringAfterLast('_')
        return if (tail.isBlank()) transcriptId.takeLast(6) else tail.take(6)
    }
}
