package com.zenotv.app.ui

import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.zenotv.app.R
import com.zenotv.app.player.MpvProbe
import com.zenotv.app.player.VlcProbe
import com.zenotv.app.report.ErrorReporter
import com.zenotv.app.selftest.SelfTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Self-test — UI_SPEC §3.13: 7 tests (EPG removed), each with a status
 * (not run / running / passed / failed / skipped), "Lancer le test"
 * (first focus), summary "n / 7", and a report of what works / what
 * doesn't. Real checks run in SelfTest.run (selftest/ owner — 34
 * checks); this screen groups them under the 7 spec headings and
 * names the underlying checks in each row's detail line, so nothing
 * is claimed that was not actually checked. The mpv native probe
 * (MpvProbe.probe — loads libmpv, creates + destroys a throwaway
 * instance) runs here too and folds into the engine row: it proves
 * the .so files load and mpv initialises, not that a real stream
 * plays (that stays for the coach's real-device test).
 */
class SelfTestActivity : FullScreenActivity() {

    private var lastResult: SelfTest.Result? = null
    private lateinit var testsList: RecyclerView
    private lateinit var summaryText: TextView

    private val rows = mutableListOf<SelfTestRow>()
    private val adapter = SelfTestAdapter(rows)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_self_test)
        SideRail.bind(this, RailSection.SETTINGS, collapsed = false)

        testsList = findViewById(R.id.testsList)
        summaryText = findViewById(R.id.summaryText)
        testsList.layoutManager = LinearLayoutManager(this)
        testsList.adapter = adapter
        resetRows()

        findViewById<View>(R.id.btnRunTest).setOnClickListener { runTests() }
        findViewById<View>(R.id.btnSendReport).setOnClickListener {
            val result = lastResult ?: return@setOnClickListener
            val detail = result.checks.joinToString("\n") {
                "${it.id}:${it.status}:${it.detail}"
            }
            ErrorReporter.report(
                this, "self-test",
                "Self-test: ${result.passed} passed, ${result.failed} failed, ${result.skipped} skipped",
                extra = mapOf("detail" to detail)
            )
            Toast.makeText(this, R.string.report_sent, Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.btnCloseTest).setOnClickListener { finish() }
    }

    override fun firstFocusableView(): View = findViewById(R.id.btnRunTest)

    override fun onResume() {
        super.onResume()
        findViewById<View>(R.id.btnRunTest).post {
            findViewById<View>(R.id.btnRunTest).requestFocus()
        }
    }

    private fun resetRows() {
        rows.clear()
        rows += SelfTestRow(getString(R.string.ui_test_engine), "", TestStatus.NOT_RUN)
        rows += SelfTestRow(getString(R.string.ui_test_dns), "", TestStatus.NOT_RUN)
        rows += SelfTestRow(getString(R.string.ui_test_stream), "", TestStatus.NOT_RUN)
        rows += SelfTestRow(getString(R.string.ui_test_audio), "", TestStatus.NOT_RUN)
        rows += SelfTestRow(getString(R.string.ui_test_subs), "", TestStatus.NOT_RUN)
        rows += SelfTestRow(getString(R.string.ui_test_remote), "", TestStatus.NOT_RUN)
        rows += SelfTestRow(getString(R.string.ui_test_storage), "", TestStatus.NOT_RUN)
        adapter.submit(rows)
    }

    private fun runTests() {
        for (row in rows) {
            row.status = TestStatus.RUNNING
            row.detail = getString(R.string.ui_test_running)
        }
        adapter.submit(rows)
        summaryText.visibility = View.GONE
        findViewById<View>(R.id.btnSendReport).visibility = View.GONE
        lifecycleScope.launch {
            val result = SelfTest.run(this@SelfTestActivity)
            lastResult = result
            // mpv native probe: libmpv load + throwaway init/destroy.
            val (mpvOk, mpvDetail) = withContext(Dispatchers.IO) {
                MpvProbe.probe(this@SelfTestActivity)
            }
            // VLC native probe (v1.0.4): libVLC load + throwaway
            // init/destroy — the same real check the mpv probe does.
            val (vlcOk, vlcDetail) = withContext(Dispatchers.IO) {
                VlcProbe.probe(this@SelfTestActivity)
            }
            val byId = result.checks.associateBy { it.id }
            // Group the real checks under the 7 spec headings.
            applyGroup(0, listOf("exo", "vlc", "pipeline", "coexist"), byId)
            // Fold the native probes into the engine row.
            rows[0].detail = listOf(rows[0].detail, "mpv: $mpvDetail", "vlc: $vlcDetail")
                .filter { it.isNotBlank() }.joinToString("; ")
            if (!mpvOk || !vlcOk) rows[0].status = TestStatus.FAIL
            applyGroup(1, listOf("dns"), byId)
            applyGroup(2, listOf("network", "update", "reporter"), byId)
            applyGroup(3, listOf("exo", "vlc"), byId)
            applyGroup(4, listOf("pipeline"), byId)
            applyGroup(5, listOf("remote", "coexist"), byId)
            applyGroup(6, listOf("db", "storage", "mediastore", "permission", "notif", "m3u", "ua"), byId)
            adapter.submit(rows)
            val passed = rows.count { it.status == TestStatus.PASS }
            summaryText.visibility = View.VISIBLE
            summaryText.text = getString(R.string.ui_selftest_summary, passed)
            findViewById<TextView>(R.id.resultsText).text =
                result.checks.joinToString("\n") {
                    "${it.name} — ${it.status}: ${it.detail}"
                }
            findViewById<View>(R.id.btnSendReport).visibility = View.VISIBLE
        }
    }

    private fun applyGroup(
        rowIndex: Int,
        checkIds: List<String>,
        byId: Map<String, SelfTest.Check>
    ) {
        val checks = checkIds.mapNotNull { byId[it] }
        if (checks.isEmpty()) {
            rows[rowIndex].status = TestStatus.SKIP
            rows[rowIndex].detail = getString(R.string.ui_test_skip)
            return
        }
        rows[rowIndex].status = when {
            checks.any { it.status == SelfTest.Status.FAIL } -> TestStatus.FAIL
            checks.all { it.status == SelfTest.Status.SKIP } -> TestStatus.SKIP
            else -> TestStatus.PASS
        }
        rows[rowIndex].detail = checks.joinToString("; ") {
            "${it.name}: ${it.detail}"
        }
    }
}
