package gm.tieba.tabswitch.hooker

import android.app.Activity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PickerResultsTest {
    private data class Page(val name: String)
    private val first = Page("settings")
    private val second = Page("settings")
    private val results = PickerResults<Page, String>()
    private val received = mutableListOf<String?>()

    @Test
    fun canceledResultCannotDeliverAddressOrBeReused() {
        for (code in 5141..5145) {
            results[first, code] = { received.add(it) }
            results.dispatch(first, code, Activity.RESULT_CANCELED, "ignored")
            results.dispatch(first, code, Activity.RESULT_OK, "late")
        }
        assertEquals(List(5) { null }, received)
    }

    @Test
    fun destroyingOnePageDoesNotCancelAnotherWithSameCode() {
        results[first, 5142] = { error("销毁后不应回调") }
        results[second, 5142] = { received.add(it) }
        results.clear(first)
        results.dispatch(first, 5142, Activity.RESULT_OK, "old")
        results.dispatch(second, 5142, Activity.RESULT_OK, "new")
        assertEquals(listOf("new"), received)
    }

    @Test
    fun failedLaunchAndHandlerExceptionConsumeOnlyTheirOwnRequest() {
        results[first, 5141] = { error("启动失败后不应回调") }
        results[first, 5143] = { received.add(it); error("模拟回调失败") }
        results.remove(first, 5141)
        results.dispatch(first, 5141, Activity.RESULT_OK, "old")
        assertThrows(IllegalStateException::class.java) {
            results.dispatch(first, 5143, Activity.RESULT_OK, "valid")
        }
        results.dispatch(first, 5143, Activity.RESULT_OK, "duplicate")
        assertEquals(listOf("valid"), received)
    }
}
