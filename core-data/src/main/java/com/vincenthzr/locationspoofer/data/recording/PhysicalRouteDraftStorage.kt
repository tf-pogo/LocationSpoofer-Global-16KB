package com.vincenthzr.locationspoofer.data.recording

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.InputStreamReader

/**
 * 录制草稿的持久化抽象。
 *
 * 只做"读写一份草稿"，不参与状态机；所有异常都向上抛，由
 * [PhysicalRouteRecorder] 把失败降级成 [PhysicalRouteIssue.STORAGE]。这样"存储坏了"和
 * "没有草稿"不会被混为一谈。
 */
interface PhysicalRouteDraftStorage {

    /** 读取草稿；没有草稿返回 `null`，读取/解析失败抛异常。 */
    fun load(): PhysicalRouteDraft?

    /** 覆盖写入草稿（必须原子写，中途被杀不能留下半个文件）。 */
    fun save(draft: PhysicalRouteDraft)

    /** 删除草稿；失败抛异常。 */
    fun clear()
}

/**
 * 基于 [AtomicFile] 的实现：写到 `noBackupFilesDir`，不进系统备份（草稿是本机临时状态，
 * 跟着备份恢复到另一台设备没有意义）。
 *
 * `AtomicFile` 的 `startWrite/finishWrite` 会把内容写到 `<name>.new` 再 rename 覆盖，
 * 因此进程在写入途中被杀也只会留下旧文件或 `.new`，不会读到半截 JSON。
 */
class AtomicPhysicalRouteDraftStorage(context: Context) : PhysicalRouteDraftStorage {

    private val file = AtomicFile(
        File(context.applicationContext.noBackupFilesDir, FILE_NAME)
    )

    override fun load(): PhysicalRouteDraft? {
        val baseFile = file.baseFile
        val backupFile = File(baseFile.path + BACKUP_SUFFIX)
        // 与 3.0.20 一致：主文件与 .bak 都不存在才认为"没有草稿"
        if (!baseFile.exists() && !backupFile.exists()) return null

        file.openRead().use { input ->
            require(input.channel.size() <= PhysicalRouteDraft.MAX_JSON_CHARS) {
                "draft file too large"
            }
            val text = InputStreamReader(input, Charsets.UTF_8).buffered(BUFFER_SIZE).use {
                it.readText()
            }
            return PhysicalRouteDraft.decode(text)
        }
    }

    override fun save(draft: PhysicalRouteDraft) {
        val output = file.startWrite()
        try {
            output.write(draft.encode().toByteArray(Charsets.UTF_8))
            file.finishWrite(output)
        } catch (t: Throwable) {
            file.failWrite(output)
            throw t
        }
    }

    override fun clear() {
        file.delete()
        val baseFile = file.baseFile
        val backupFile = File(baseFile.path + BACKUP_SUFFIX)
        check(!baseFile.exists() && !backupFile.exists()) { "draft file still present after delete" }
    }

    companion object {
        /** 草稿文件名（位于 `Context#getNoBackupFilesDir()`） */
        const val FILE_NAME: String = "physical-route-draft.json"

        private const val BUFFER_SIZE = 8192
        private const val BACKUP_SUFFIX = ".bak"
    }
}
