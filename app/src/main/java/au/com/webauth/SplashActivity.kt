package au.com.webauth

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import au.com.webauth.data.VaultStore
import kotlinx.coroutines.launch

class SplashActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_splash)
        // D-44: retry any local cleanup whose first attempt failed, before the
        // main screen chooses a store.
        lifecycleScope.launch {
            runCatching { VaultStore(applicationContext).retryPendingCleanups() }
        }
        val openServices = intent?.action == "au.com.webauth.OPEN_SERVICES" ||
            (intent?.data?.scheme == "webauth" && intent?.data?.host == "connected-apps")
        Handler(Looper.getMainLooper()).postDelayed({
            val next = Intent(this, MainActivity::class.java)
            if (openServices) next.putExtra(MainActivity.EXTRA_OPEN_SERVICES, true)
            startActivity(next)
            finish()
        }, 1200)
    }
}
