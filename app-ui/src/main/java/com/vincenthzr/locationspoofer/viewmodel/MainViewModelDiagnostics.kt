package com.vincenthzr.locationspoofer.viewmodel

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import com.vincenthzr.locationspoofer.data.diagnostics.DiagnosticsExporter
import com.vincenthzr.locationspoofer.ui.BuildConfig
import com.vincenthzr.locationspoofer.ui.R
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch

/** 一键导出诊断日志（Hook 运行状态页顶栏入口），完成后 Toast 路径并复制到剪贴板。 */
internal fun MainViewModel.exportDiagnostics(context: Context) {
    viewModelScope.launch {
        val result = DiagnosticsExporter.export(
            context,
            versionName = BuildConfig.VERSION_NAME,
            globalScheme = BuildConfig.GLOBAL_SCHEME,
        )
        result.onSuccess { out ->
            val msg = context.getString(R.string.diagnostics_export_done, out.primaryFile.path)
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            runCatching {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("path", out.primaryFile.path))
            }
        }.onFailure {
            val msg = context.getString(R.string.diagnostics_export_failed, it.message ?: "")
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
        }
    }
}
