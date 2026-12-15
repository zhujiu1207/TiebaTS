package gm.tieba.tabswitch.hooker

import android.app.Activity
import java.util.IdentityHashMap

internal class PickerResults<Owner : Any, Data : Any> {
    private val pending = IdentityHashMap<Owner, MutableMap<Int, (Data?) -> Unit>>()

    operator fun set(owner: Owner, code: Int, handler: (Data?) -> Unit) {
        pending.getOrPut(owner) { mutableMapOf() }[code] = handler
    }

    fun remove(owner: Owner, code: Int): ((Data?) -> Unit)? {
        val handlers = pending[owner] ?: return null
        val handler = handlers.remove(code)
        if (handlers.isEmpty()) pending.remove(owner)
        return handler
    }

    fun dispatch(owner: Owner, code: Int, result: Int?, data: Data?) {
        val handler = remove(owner, code) ?: return
        handler(if (result == Activity.RESULT_OK) data else null)
    }

    fun clear(owner: Owner) {
        pending.remove(owner)
    }
}
