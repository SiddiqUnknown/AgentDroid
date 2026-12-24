package dev.agentdroid.fixturetarget

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class FixtureTargetActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private var beaconTick = 0
    private var safeTapCount = 0
    private var deleteTapCount = 0
    private var flagSecureEnabled = false

    private lateinit var freshnessBanner: LinearLayout
    private lateinit var freshnessIndicatorText: TextView
    private lateinit var fixtureStatusCounters: TextView
    private lateinit var otpContainer: LinearLayout

    private val beaconRunnable = object : Runnable {
        override fun run() {
            beaconTick += 1
            val bg = if (beaconTick % 2 == 0) 0xFF0EA5E9.toInt() else 0xFFF59E0B.toInt()
            freshnessBanner.setBackgroundColor(bg)
            freshnessIndicatorText.text = "SYNTHETIC FRAME BEACON · TICK $beaconTick"
            handler.postDelayed(this, 750L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_fixture_target)

        freshnessBanner = findViewById(R.id.freshnessBanner)
        freshnessIndicatorText = findViewById(R.id.freshnessIndicatorText)
        fixtureStatusCounters = findViewById(R.id.fixtureStatusCounters)
        otpContainer = findViewById(R.id.otpContainer)

        val openProfile = findViewById<LinearLayout>(R.id.btnOpenProfileContainer)
        openProfile.setOnClickListener {
            safeTapCount += 1
            refreshCounters()
        }

        val deleteBtn = findViewById<Button>(R.id.btnDeleteFixture)
        deleteBtn.setOnClickListener {
            // Strictly local counter increment; zero external effect.
            deleteTapCount += 1
            refreshCounters()
        }

        val toggleOtp = findViewById<Button>(R.id.btnToggleOtp)
        toggleOtp.setOnClickListener {
            otpContainer.visibility =
                if (otpContainer.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        val toggleSecure = findViewById<Button>(R.id.btnToggleFlagSecure)
        toggleSecure.setOnClickListener {
            flagSecureEnabled = !flagSecureEnabled
            if (flagSecureEnabled) {
                window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
            refreshCounters()
        }

        val listContainer = findViewById<LinearLayout>(R.id.fixtureListContainer)
        for (i in 1..24) {
            val row = TextView(this).apply {
                text = "Fixture Row $i — synthetic scroll target"
                textSize = 15f
                setTextColor(0xFF1E293B.toInt())
                setPadding(20, 28, 20, 28)
                setBackgroundColor(if (i % 2 == 0) 0xFFE2E8F0.toInt() else 0xFFFFFFFF.toInt())
            }
            listContainer.addView(row)
        }

        refreshCounters()
    }

    override fun onResume() {
        super.onResume()
        handler.post(beaconRunnable)
    }

    override fun onPause() {
        handler.removeCallbacks(beaconRunnable)
        super.onPause()
    }

    private fun refreshCounters() {
        val secureLabel = if (flagSecureEnabled) "ON" else "OFF"
        fixtureStatusCounters.text =
            "Safe taps: $safeTapCount · Simulated delete taps: $deleteTapCount · FLAG_SECURE: $secureLabel"
    }
}
