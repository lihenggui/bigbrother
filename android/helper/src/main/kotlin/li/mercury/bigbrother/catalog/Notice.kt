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

package li.mercury.bigbrother.catalog

import android.os.Binder
import android.os.IBinder
import android.os.Parcel

/**
 * The callback interfaces are internal to the framework, so a plain
 * [Binder] stands in for their stubs.
 */
internal class Notice(private val receive: (Int, Parcel) -> Unit) : Binder() {
    constructor(changed: () -> Unit) : this({ _, _ -> changed() })

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code !in IBinder.FIRST_CALL_TRANSACTION..IBinder.LAST_CALL_TRANSACTION) {
            return super.onTransact(code, data, reply, flags)
        }
        receive(code, data)
        return true
    }
}

/** A [Notice] as the framework callback interface named [type], to pass where one is expected. */
internal fun noticeAs(type: String, changed: () -> Unit): Any = BinderCallback(type).wrap(Notice(changed))

internal class BinderCallback(private val name: String) {
    val type: Class<*> = Class.forName(name)
    private val stub = Class.forName("$name\$Stub")

    fun code(method: String): Int = stub.getDeclaredField("TRANSACTION_$method").apply {
        isAccessible = true
    }.getInt(null)

    fun wrap(notice: Notice): Any = stub.getMethod("asInterface", IBinder::class.java).invoke(null, notice)!!

    fun read(receive: (Int, Parcel) -> Unit): Any = wrap(
        Notice { code, data ->
            data.enforceInterface(name)
            receive(code, data)
        },
    )
}
