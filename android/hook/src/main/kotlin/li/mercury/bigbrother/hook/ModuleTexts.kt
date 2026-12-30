/*
 * Copyright (C) 2026 Mercury Li
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License version 3 as
 * published by the Free Software Foundation.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package li.mercury.bigbrother.hook

import android.annotation.SuppressLint
import android.content.Context

/**
 * The hook's texts from the installed APK, looked up by name.
 *
 * After an app update, the hook loaded before it runs until the app replaces it or the device restarts. Its resource
 * ids can belong to other texts in the new APK. res/raw/hook_keep.xml keeps these texts in the release build.
 */
internal class ModuleTexts(private val module: Context) {
    @SuppressLint("DiscouragedApi")
    fun get(name: String, vararg arguments: Any): String = module.getString(module.resources.getIdentifier(name, "string", module.packageName), *arguments)
}
