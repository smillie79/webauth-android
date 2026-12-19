package au.com.webauth.debug

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import androidx.room.Room
import au.com.webauth.data.ConsistencyFaults
import au.com.webauth.data.VaultRepository
import au.com.webauth.data.WebAuthDatabase
import kotlinx.coroutines.runBlocking
import java.io.File

/**
 * D-23 (debug builds only). Runs in the separate ":crashvictim" process.
 * Opens the test database, starts the requested repository operation and,
 * at the scenario's commit point (inside the open Room transaction), writes a
 * marker file and blocks until the test kills this process with
 * android.os.Process.killProcess. That is a genuine OS process termination
 * mid-transaction, not a simulated exception.
 */
class CrashVictimService : Service() {
    override fun onBind(intent: Intent): IBinder {
        val dbName = requireNotNull(intent.getStringExtra(CrashScenarios.EXTRA_DB))
        val scenario = requireNotNull(intent.getStringExtra(CrashScenarios.EXTRA_SCENARIO))
        val marker = File(requireNotNull(intent.getStringExtra(CrashScenarios.EXTRA_MARKER)))
        val appContext = applicationContext
        Thread({
            val target = CrashScenarios.commitPoint(scenario)
            val faults = object : ConsistencyFaults {
                override fun beforeCommit(kind: String) {
                    if (kind != target) return
                    marker.writeText(kind)
                    // Hold the transaction open until the process is killed.
                    while (true) Thread.sleep(60_000L)
                }
            }
            val db = Room.databaseBuilder(appContext, WebAuthDatabase::class.java, dbName)
                .addMigrations(WebAuthDatabase.MIGRATION_1_2, WebAuthDatabase.MIGRATION_2_3)
                .build()
            runBlocking { CrashScenarios.run(scenario, VaultRepository(db, faults = faults), appContext) }
        }, "crash-victim").start()
        return Binder()
    }
}
