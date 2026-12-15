package fr.eande.witmotion

import android.bluetooth.BluetoothGatt
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Android runs one GATT operation at a time per connection: a write or read issued while
 * another is in flight is rejected. Each queued op returns whether it started. [enqueue]
 * starts the op at once when nothing is in flight; otherwise the op waits until the caller
 * calls [next] from the in-flight op's completion callback, or until [OP_TIMEOUT_MS] has
 * passed: the stack sometimes loses a completion callback. A timeout is handed to [onTimeout]
 * (the owner drops the link, so the reconnect re-applies everything), or starts the next op
 * when there is none. An op queued with [enqueueOptional] only starts the next op on its timeout.
 * A callback that can also come unasked, or late after its op timed out, calls [complete] with its op instead.
 */
internal class GattOpQueue(private val onTimeout: ((BluetoothGatt) -> Unit)? = null) {
    private val ops = ArrayDeque<Pair<Boolean, (BluetoothGatt) -> Boolean>>()
    private var busy = false
    private var inFlightOptional = false
    private var inFlight: ((BluetoothGatt) -> Boolean)? = null
    private var generation = 0
    private val handler by lazy { Handler(Looper.getMainLooper()) }

    /** Drops pending ops; call on (re)connect and disconnect, when no callback will arrive. */
    @Synchronized
    fun clear() {
        ops.clear()
        busy = false
        inFlight = null
        generation++
    }

    fun enqueue(gatt: BluetoothGatt, op: (BluetoothGatt) -> Boolean): Unit = add(gatt, false, op)

    /** Like [enqueue], but a timeout of this op only starts the next one. */
    fun enqueueOptional(gatt: BluetoothGatt, op: (BluetoothGatt) -> Boolean): Unit = add(gatt, true, op)

    @Synchronized
    private fun add(gatt: BluetoothGatt, optional: Boolean, op: (BluetoothGatt) -> Boolean) {
        ops.addLast(optional to op)
        if (!busy) next(gatt)
    }

    /** Like [next], only when [op] is the op in flight; returns whether it was. */
    @Synchronized
    fun complete(gatt: BluetoothGatt, op: (BluetoothGatt) -> Boolean): Boolean {
        if (!busy || inFlight !== op) return false
        next(gatt)
        return true
    }

    /** Starts the next op that accepts to start; ops that fail to start or throw are dropped. */
    @Synchronized
    fun next(gatt: BluetoothGatt) {
        while (true) {
            val (optional, op) = ops.removeFirstOrNull() ?: break
            val started = try {
                op(gatt)
            } catch (e: Exception) {
                Log.w(TAG, "GATT op failed to start", e)
                false
            }
            if (started) {
                busy = true
                inFlightOptional = optional
                inFlight = op
                val started = ++generation
                handler.postDelayed({ timeOut(gatt, started) }, OP_TIMEOUT_MS)
                return
            }
        }
        busy = false
        inFlight = null
        generation++
    }

    @Synchronized
    private fun timeOut(gatt: BluetoothGatt, started: Int) {
        if (!busy || generation != started) return
        Log.w(TAG, "GATT op got no completion in $OP_TIMEOUT_MS ms, moving on")
        if (inFlightOptional) next(gatt) else onTimeout?.invoke(gatt) ?: next(gatt)
    }

    private companion object {
        const val TAG = "GattOpQueue"
        const val OP_TIMEOUT_MS = 2_000L
    }
}
