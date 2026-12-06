package com.homephotobackup.app.data

import android.content.Context
import androidx.core.content.edit

/**
 * 전체 백업에서 뺄 폴더. 기본값은 모든 폴더 포함이며, 나중에 새로 생긴 폴더도 포함된다.
 * 휴대폰 파일은 건드리지 않고 이 앱의 설정에만 저장한다.
 */
class FolderPrefs(context: Context) {

    private val prefs = context.getSharedPreferences("folders", Context.MODE_PRIVATE)

    fun excluded(): Set<Long> =
        prefs.getStringSet(KEY_EXCLUDED, emptySet()).orEmpty().mapNotNull { it.toLongOrNull() }.toSet()

    fun setExcluded(ids: Set<Long>) = prefs.edit(commit = true) {
        putStringSet(KEY_EXCLUDED, ids.map { it.toString() }.toSet())
    }

    private companion object {
        const val KEY_EXCLUDED = "excluded"
    }
}
