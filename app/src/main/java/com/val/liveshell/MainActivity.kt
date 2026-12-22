package com.`val`.liveshell

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class MainActivity : Activity() {

    companion object {
        private const val REQ_SCREEN_CAPTURE = 2001
        private const val REQ_FILE_CHOOSER = 2002
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var webView: WebView
    private lateinit var agentLayer: FrameLayout
    private lateinit var brain: LocalBrainManager
    private lateinit var db: VALDatabase
    private lateinit var wsManager: VALWebSocketManager
    private lateinit var voiceEngine: VALVoiceEngine
    private lateinit var radarEngine: VALRadarEngine
    private lateinit var screenVision: VALScreenVision
    private lateinit var alarmScheduler: VALAlarmScheduler
    private lateinit var overlayManager: VALOverlayManager
    private lateinit var sensorEngine: VALSensorEngine
    private lateinit var bridge: VALBridge

    private lateinit var drawerLayout: LinearLayout
    private lateinit var codeEditor: EditText
    private lateinit var consoleText: TextView
    private lateinit var fabBtn: TextView

    private var drawerMode: String = "HTML" // HTML | FORMULA | MODULE
    private var activeModuleName: String = "sample_ev_streak.js"

    private val agentTabs = ConcurrentHashMap<String, WebView>()
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var lastSharedJson: String = "{}"
    private var bootWatchdogRunnable: Runnable? = null
    private var bootPending = false
    private var bootFatalErrors = 0
    @Volatile private var isActivityVisible = false

    private val sampleStrategyJs = """
// VAL OS v5.0 Live JS Strategy Runner (Paper Mode Only)
// Runs on every LOCK round (plus live preview every ~1.5s).
// Available ctx fields:
// ctx.snap (px, dCvd3, dCvd5, bb1500, sb1500, obi20, ofiZ, pullB, pullA, addB, addA, fillB, fillA, liqL5, liqS5, pGap, pps, sprd, abs, fake)
// ctx.bd (total, minReq, pUp, pDown, evUp, evDown, multUp, multDown)
// ctx.chart (bars1s, bars5s, tape, liqs)
// ctx.obs (price, targetPrice, phase, remainingMs, multUp, multDown, recent)
// ctx.isWeekend, ctx.istHour, ctx.helpers ({ abs, min, max, round, clamp })
// Return: { dir: 'UP' | 'DOWN' | 'SKIP', score: number, reason: string }

function evaluate(ctx) {
  var s = ctx.snap || {};
  var bd = ctx.bd || {};
  if (!s.valid || (s.pps || 0) < 2) {
    return { dir: 'SKIP', score: 0, reason: 'LOW_TAPE' };
  }
  var cvd = Number(s.dCvd3 || 0);
  var burstDiff = Number(s.bb1500 || 0) - Number(s.sb1500 || 0);
  var wallBias = (Number(s.addB || 0) - Number(s.addA || 0)) + (Number(s.pullA || 0) - Number(s.pullB || 0));
  var score = (cvd / 120000) + (burstDiff / 100000) + (wallBias / 250000);
  if (score >= 1.2 && Number(bd.evUp || 0) > 0) {
    return { dir: 'UP', score: ctx.helpers.round(score * 100) / 100, reason: 'CVD+WALL_UP' };
  }
  if (score <= -1.2 && Number(bd.evDown || 0) > 0) {
    return { dir: 'DOWN', score: ctx.helpers.round(score * 100) / 100, reason: 'CVD+WALL_DN' };
  }
  return { dir: 'SKIP', score: ctx.helpers.round(score * 100) / 100, reason: 'NO_EV_EDGE' };
}
    """.trimIndent()

    private val defaultHtml = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<title>VAL OS v5.0 — Predik Control</title>
<style>
  *{box-sizing:border-box;}
  html,body{margin:0;padding:0;background:#04070d;color:#d6f0ff;font-family:monospace;font-size:12px;}
  body{padding:10px 10px 28px;}
  .top{display:flex;align-items:center;justify-content:space-between;gap:8px;padding-right:58px;margin-bottom:8px;flex-wrap:wrap;}
  h1{color:#00e5ff;letter-spacing:1.2px;margin:0;font-size:15px;}
  .sub{color:#7dd3fc;opacity:.8;font-size:10px;}
  .grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(300px,1fr));gap:8px;}
  .card{border:1px solid #00e5ff38;border-radius:8px;background:#081220;padding:9px 10px;}
  .v5card{border:1px solid #0ea5e988;background:#071324;margin-bottom:8px;}
  .card h2{margin:0 0 6px;font-size:11px;color:#38bdf8;letter-spacing:.8px;display:flex;justify-content:space-between;align-items:center;gap:6px;flex-wrap:wrap;}
  .row{display:flex;justify-content:space-between;align-items:center;gap:6px;flex-wrap:wrap;line-height:1.55;}
  .wrap{display:flex;gap:5px;flex-wrap:wrap;align-items:center;margin-top:5px;}
  .ok{color:#34d399;} .bad{color:#fb7185;} .warn{color:#fbbf24;} .dim{color:#94a3b8;} .cy{color:#22d3ee;} .pur{color:#c084fc;}
  .pill{padding:2px 6px;border-radius:4px;background:#0f1f36;border:1px solid #1e3a5f;font-size:10px;}
  .pillOk{background:#052e23;border-color:#10b98188;color:#6ee7b7;}
  .pillBad{background:#3b0a18;border-color:#f43f5e88;color:#fda4af;}
  .pillWarn{background:#382605;border-color:#f59e0b88;color:#fcd34d;}
  .chipU{background:#064e3b;color:#6ee7b7;padding:1px 5px;border-radius:3px;font-size:10px;font-weight:bold;}
  .chipD{background:#7f1d1d;color:#fda4af;padding:1px 5px;border-radius:3px;font-size:10px;font-weight:bold;}
  button{background:#0284c7;color:#fff;border:none;border-radius:5px;padding:5px 9px;font-family:monospace;font-size:10px;font-weight:bold;cursor:pointer;}
  button.alt{background:#1e293b;border:1px solid #334155;}
  button.good{background:#059669;}
  button.bad{background:#be123c;}
  button.warnBtn{background:#b45309;}
  button.sm{padding:3px 6px;font-size:10px;}
  button.on{background:#0369a1;border:1px solid #38bdf8;}
  input,textarea{background:#030812;color:#e2e8f0;border:1px solid #1e3a5f;border-radius:5px;padding:6px;font-family:monospace;font-size:11px;width:100%;}
  textarea{resize:vertical;min-height:46px;}
  canvas{width:100%;height:145px;background:#030710;border:1px solid #122640;border-radius:5px;display:block;}
  .feedbox{max-height:110px;overflow-y:auto;font-size:10px;line-height:1.45;background:#030710;border:1px solid #122640;border-radius:4px;padding:4px 6px;}
  .tRow{display:flex;justify-content:space-between;gap:6px;border-bottom:1px solid #0e1c30;padding:1px 0;}
  .kvgrid{display:grid;grid-template-columns:repeat(auto-fit,minmax(88px,1fr));gap:4px;margin-top:5px;}
  .kv{background:#040b16;border:1px solid #142a47;border-radius:4px;padding:3px 5px;font-size:10px;}
  .cgrid{display:grid;grid-template-columns:repeat(auto-fit,minmax(120px,1fr));gap:6px;margin-top:4px;}
  .ccard{background:#040b16;border:1px solid #0ea5e955;border-radius:5px;padding:6px;position:relative;}
  .ccard .del{position:absolute;top:2px;right:4px;background:transparent;color:#94a3b8;padding:0 3px;font-size:11px;}
  .v5split{display:grid;grid-template-columns:repeat(auto-fit,minmax(240px,1fr));gap:6px;margin-top:6px;}
  .subbox{background:#040b16;border:1px solid #152b47;border-radius:6px;padding:6px 8px;}
  .warnbar{background:#3b0a18;border:1px solid #fb7185;color:#fecdd3;border-radius:5px;padding:5px 8px;margin-bottom:6px;font-size:10px;font-weight:bold;display:none;}
  pre{margin:5px 0 0;padding:6px;background:#020612;border:1px solid #1e293b;border-radius:4px;font-size:10px;white-space:pre-wrap;word-break:break-word;max-height:140px;overflow-y:auto;color:#cbd5e1;}
  details{border:1px solid #1e3a5f;border-radius:7px;background:#060e1a;padding:6px 9px;margin-top:8px;}
  summary{cursor:pointer;color:#7dd3fc;font-size:11px;font-weight:bold;}
  label.chk{display:flex;align-items:center;gap:4px;font-size:10px;color:#cbd5e1;}
  label.chk input{width:auto;margin:0;}
  .listItem{border:1px solid #152b47;background:#040b16;border-radius:5px;padding:5px 7px;margin-top:4px;font-size:10px;}
</style>
</head>
<body>
  <div class="top">
    <div>
      <h1>VAL OS v5.0 — PREDIK CONTROL</h1>
      <div class="sub" id="sysBar">Initializing native bridge...</div>
    </div>
    <div class="wrap" style="margin-top:0;">
      <span class="pill" id="pFeedPill">INIT</span>
      <button id="pToggle" onclick="toggleLab()">PAUSE</button>
    </div>
  </div>

  <!-- VAL OS v5.0 LIVE CONTROL + CHALLENGER LAB + ARCHIVE -->
  <div class="card v5card">
    <h2>
      <span>v5.0 ENGINE (10s · t-2s · 1s GATE)</span>
      <span class="wrap" style="margin-top:0;">
        <span class="pill" id="v5MausamPill">MAUSAM: --</span>
        <span class="pill" id="v5SyncPill">SYNC: WAIT</span>
        <span class="pill" id="v5TabPill">TAB: --</span>
        <span class="pill" id="v5AwakePill">AWAKE: --</span>
        <span class="pill" id="v5CapPill">CAP: --</span>
      </span>
    </h2>
    <div id="v5WarnBar" class="warnbar"></div>
    <div class="v5split">
      <div class="subbox">
        <div class="row">
          <span class="dim" style="font-size:10px;">MAIN CONTROL</span>
          <span class="dim" style="font-size:10px;" id="v5RoundMeta">ROUND: --</span>
        </div>
        <div class="row" style="margin-top:2px;">
          <b id="v5Act" class="cy" style="font-size:15px;">WAIT</b>
          <span id="v5Stage" class="pill">--</span>
          <span id="v5Rem" class="warn">--</span>
        </div>
        <div class="dim" id="v5Reason" style="font-size:10px;margin-top:2px;">Waiting for 10s PREDICT window...</div>
        <div class="row" style="margin-top:4px;font-size:10px;">
          <span>MAIN W/L/S: <b id="v5MainWls">0/0/0 (0%)</b></span>
          <span class="dim" id="v5LockTag">UNLOCKED</span>
        </div>
        <div class="kvgrid" id="v5MausamGrid"></div>
      </div>

      <div class="subbox" style="border-color:#a855f755;">
        <div class="row">
          <span class="pur" style="font-size:10px;font-weight:bold;">SHADOW / LAB (~90% ZONE HUNT)</span>
          <span class="dim" id="v5ChRel" style="font-size:10px;">--</span>
        </div>
        <div class="row" style="margin-top:2px;">
          <b id="v5ChAct" class="pur" style="font-size:15px;">SKIP</b>
          <span id="v5ChConf" class="pill">--%</span>
          <span id="v5ChStage" class="pill">SEED</span>
        </div>
        <div class="dim" id="v5ChZone" style="font-size:10px;margin-top:2px;">Independent sandbox (no main override)</div>
        <div class="row" style="margin-top:4px;font-size:10px;">
          <span>LAB W/L/S: <b id="v5ChWls">0/0/0 (0%)</b></span>
          <span>V90: <b id="v5ChV90" class="ok">0</b></span>
        </div>
        <div class="row dim" style="font-size:9px;margin-top:2px;">
          <span>OppBeatMain: <b id="v5ChOpp">0</b> | BlockedLeaks: <b id="v5ChLeaks">0</b></span>
          <span>Samples: <b id="v5ChSamples">0</b></span>
        </div>
      </div>
    </div>

    <div class="row" style="margin-top:6px;font-size:10px;">
      <span id="v5ArchLine" class="dim">Archive: 0 frames | 0 rounds | 0 MB | Free: -- GB</span>
      <span id="v5ArchLock" class="pill pillOk">AUTO-DEL: OFF</span>
    </div>

    <div class="wrap" style="margin-top:6px;">
      <button class="alt sm" id="btnV5Pause" onclick="v5TogglePause()">PAUSE V5</button>
      <button class="bad sm" id="btnV5Kill" onclick="v5ToggleKill()">KILL</button>
      <button class="alt sm" id="btnV5Awake" onclick="v5ToggleAwake()">AWAKE OVR</button>
      <button class="alt sm" id="btnV5Dim" onclick="v5ToggleDim()">DIM: OFF</button>
      <button class="alt sm" id="btnV5Cap" onclick="v5ToggleCap()">CAP: ON</button>
      <button class="good sm" onclick="v5SnapNow()">SNAP</button>
      <button class="alt sm" id="btnV5Arch" onclick="v5ToggleArch()">ARCH: ON</button>
      <button class="alt sm" id="btnV5Split" onclick="v5ToggleSplit()">SPLIT: OFF</button>
      <button class="alt sm" onclick="v5Recal()">RECAL</button>
      <button class="alt sm" onclick="v5Audit()">AUDIT LAB</button>
    </div>
  </div>

  <!-- GEMINI SEARCH / INSTRUCTION BAR -->
  <div class="card" style="margin-bottom:8px;">
    <h2>
      <span>GEMINI STRATEGY BAR <span class="dim" id="gemKeyBadge">[KEY: ?]</span></span>
      <span class="wrap" style="margin-top:0;">
        <button class="alt sm" onclick="toggleGemCfg()">KEY</button>
        <button class="alt sm" onclick="triggerAutoReview()">REVIEW</button>
        <button class="bad sm" id="btnRollback" onclick="rollbackFormula()" style="display:none;">ROLLBACK .bak</button>
      </span>
    </h2>
    <div id="gemCfgBox" style="display:none;margin-bottom:6px;padding:6px;background:#030812;border:1px solid #1e3a5f;border-radius:5px;">
      <div class="row" style="gap:6px;">
        <input id="gemKeyInput" type="password" placeholder="Gemini API Key (saved AES-GCM encrypted)" style="flex:2;min-width:160px;">
        <input id="gemModelInput" type="text" placeholder="gemini-3.5-flash-lite" style="flex:1;min-width:120px;">
        <button class="good sm" onclick="saveGemCfg()">SAVE</button>
        <button class="bad sm" onclick="clearGemCfg()">CLEAR</button>
      </div>
    </div>
    <textarea id="gemPrompt" placeholder="Example: Weekend fakeout strict karo, wallAdd weight 0.5 ka test candidate banao, ya naya JS indicator module likho..."></textarea>
    <div class="row" style="margin-top:5px;">
      <div class="wrap" style="margin-top:0;">
        <label class="chk"><input type="checkbox" id="chkLossSnap"> +Loss Snap</label>
        <label class="chk"><input type="checkbox" id="chkLiveSnap"> +Live Screen</label>
      </div>
      <div class="wrap" style="margin-top:0;">
        <span class="dim" id="gemCmdState">IDLE</span>
        <button onclick="sendGeminiCmd()" id="btnAskGem">ASK GEMINI</button>
      </div>
    </div>
    <div id="gemResultBox" style="display:none;margin-top:6px;padding:7px;background:#040b18;border:1px solid #0284c766;border-radius:5px;">
      <div class="row">
        <span class="cy" id="gemActTag">REPLY</span>
        <span class="wrap" style="margin-top:0;" id="gemActBtns">
          <button class="good sm" id="btnGemApply" onclick="applyPendingGem()" style="display:none;">APPLY</button>
          <button class="alt sm" id="btnGemDismiss" onclick="dismissPendingGem()" style="display:none;">DISMISS</button>
        </span>
      </div>
      <div id="gemReplyText" style="margin-top:4px;line-height:1.45;color:#e2e8f0;"></div>
      <div id="gemRootCause" class="warn" style="margin-top:3px;font-size:10px;"></div>
      <pre id="gemPayloadPre" style="display:none;"></pre>
    </div>
  </div>

  <!-- CUSTOM UI CARDS (PATCH_UI_CARD) -->
  <div class="card" id="customCardsWrap" style="margin-bottom:8px;display:none;">
    <h2><span>CUSTOM UI CARDS (ui_cards.json)</span><span class="dim" id="ccCount">0</span></h2>
    <div class="cgrid" id="customCardsGrid"></div>
  </div>

  <div class="grid">
    <!-- LIVE CHART & TAPE -->
    <div class="card">
      <h2>
        <span>BTC LIVE CHART &amp; TAPE</span>
        <span class="wrap" style="margin-top:0;">
          <button class="sm on" id="tf1Btn" onclick="setTf('1s')">1s</button>
          <button class="alt sm" id="tf5Btn" onclick="setTf('5s')">5s</button>
          <button class="alt sm" id="extraBtn" onclick="toggleExtraVenues()">EXTRA: ON</button>
        </span>
      </h2>
      <div class="row" style="font-size:11px;margin-bottom:4px;">
        <span>PX: <b id="pPx" class="cy">--</b></span>
        <span>TGT: <b id="pTgt" class="dim">--</b></span>
        <span>PHASE: <b id="pPhase">--</b></span>
        <span>REM: <b id="pRem">--</b></span>
      </div>
      <canvas id="chartCanvas" width="600" height="190"></canvas>
      <div class="row" style="margin-top:5px;">
        <span class="dim">TAPE&ge;<b id="tapeMinLbl">50k</b> | LIQ&ge;<b id="liqMinLbl">35k</b></span>
        <span class="wrap" style="margin-top:0;">
          <button class="alt sm" onclick="setThresholds(25000,20000)">25k</button>
          <button class="alt sm" onclick="setThresholds(50000,35000)">50k</button>
          <button class="alt sm" onclick="setThresholds(100000,60000)">100k</button>
          <button class="alt sm" onclick="setThresholds(250000,150000)">250k</button>
        </span>
      </div>
      <div class="row" style="margin-top:5px;align-items:stretch;">
        <div style="flex:1;min-width:130px;">
          <div class="dim" style="font-size:9px;margin-bottom:2px;">ORDER TAPE</div>
          <div class="feedbox" id="tapeBox"><span class="dim">Waiting for prints...</span></div>
        </div>
        <div style="flex:1;min-width:120px;">
          <div class="dim" style="font-size:9px;margin-bottom:2px;">LIQUIDATIONS</div>
          <div class="feedbox" id="liqBox"><span class="dim">No large liqs</span></div>
        </div>
      </div>
      <div class="wrap" id="venueBadges" style="font-size:9px;"></div>
    </div>

    <!-- DYNAMIC PARIMUTUEL EV & LIVE BREAKDOWN -->
    <div class="card">
      <h2>
        <span>PARIMUTUEL EV &amp; ENGINE</span>
        <span class="dim" id="fIdLbl">base_v1</span>
      </h2>
      <div class="row">
        <div class="pill" style="flex:1;text-align:center;">
          <div class="ok" style="font-weight:bold;">UP <span id="mUp">--</span>&times;</div>
          <div class="dim">BE:<span id="beUp">--</span>% | P:<span id="pUp">--</span>%</div>
          <div>EV: <b id="evUp">--</b></div>
        </div>
        <div class="pill" style="flex:1;text-align:center;">
          <div class="bad" style="font-weight:bold;">DOWN <span id="mDn">--</span>&times;</div>
          <div class="dim">BE:<span id="beDn">--</span>% | P:<span id="pDn">--</span>%</div>
          <div>EV: <b id="evDn">--</b></div>
        </div>
      </div>
      <div class="row" style="margin-top:5px;">
        <span>SIG: <b id="pSig">WAIT</b></span>
        <span>W/L/S: <b id="pWls">0/0/0</b></span>
        <span>NET: <b id="pNet">0.00u</b></span>
      </div>
      <div class="row" style="font-size:10px;margin-top:2px;">
        <span>RECENT: <span id="recentChips" class="dim">--</span></span>
        <span class="dim" id="pFlag">NONE</span>
      </div>
      <div class="dim" id="pEvt" style="font-size:10px;margin-top:3px;">Waiting for round...</div>
      <div class="kvgrid" id="bdGrid"></div>
      <div id="candList" style="margin-top:6px;"></div>
    </div>
  </div>

  <!-- LIVE JS STRATEGY RUNNER -->
  <div class="card" style="margin-top:8px;">
    <h2>
      <span>LIVE JS STRATEGIES (Documents/VAL_OS/modules/*.js)</span>
      <span class="wrap" style="margin-top:0;">
        <button class="alt sm" onclick="createSampleJs()">+ SAMPLE JS</button>
        <button class="alt sm" onclick="reloadJsModules()">RELOAD</button>
        <button class="alt sm" onclick="resetJsStats()">RESET STATS</button>
      </span>
    </h2>
    <div class="dim" id="jsRunnerHint" style="font-size:10px;">Zero rebuild needed: Gemini or &lt;/&gt; MOD editor saves .js files here and every LOCK round scores them in parallel.</div>
    <div id="jsStratList" style="margin-top:5px;"></div>
  </div>

  <!-- COLLAPSED LOCAL AI & HARDWARE CONTROLS -->
  <details>
    <summary>LOCAL AI (llama.cpp) &amp; DEVICE CONTROLS</summary>
    <div class="row" style="margin-top:6px;">
      <span id="brainStatLbl" class="dim">Local Brain: checking...</span>
      <span class="wrap" style="margin-top:0;">
        <button class="alt sm" onclick="scanPredikNow()">SCAN PREDIK</button>
        <button class="alt sm" onclick="toggleAutoSnap()" id="btnAutoSnap">LOCK SNAP: OFF</button>
        <button class="alt sm" onclick="reqCaptureOrSnap()">SCREEN CAP</button>
      </span>
    </div>
    <div class="row" style="margin-top:6px;gap:6px;">
      <input id="localPrompt" placeholder="Ask local Qwen model (when loaded via .gguf)..." style="flex:1;">
      <button class="alt sm" onclick="askLocal()">ASK LOCAL</button>
    </div>
    <pre id="localReplyPre" style="display:none;"></pre>
  </details>

<script>
  var DOL = String.fromCharCode(36);
  var labEnabled = true;
  var extraEnabled = true;
  var autoSnapOnLock = false;
  var currentTf = '1s';
  var tapeMinUsd = 50000;
  var liqMinUsd = 35000;
  var lastSnap = {};
  var lastStatus = {};
  var lastChart = {};
  var lastBd = {};
  var lastV5 = {};
  var v5Paused = false;
  var v5KillOn = false;
  var v5AwakeManual = false;
  var v5DimOn = false;
  var v5CapOn = true;
  var v5ArchOn = true;
  var v5SplitOn = false;
  var v5WarnMsg = '';
  var v5WarnUntil = 0;
  var tickHistory = [];
  var jsModules = [];
  var jsStats = {};
  var jsPending = {};
  var lastJsEvalMs = 0;

  var SAMPLE_JS_TEMPLATE = [
    '// VAL OS v5.0 Live JS Strategy (paper mode only)',
    'function evaluate(ctx) {',
    '  var s = ctx.snap || {};',
    '  var bd = ctx.bd || {};',
    '  if (!s.valid || (s.pps || 0) < 2) return { dir: "SKIP", score: 0, reason: "LOW_TAPE" };',
    '  var score = (Number(s.dCvd3 || 0) / 120000) + ((Number(s.bb1500 || 0) - Number(s.sb1500 || 0)) / 100000);',
    '  if (score >= 1.1 && Number(bd.evUp || 0) > 0) return { dir: "UP", score: ctx.helpers.round(score * 100) / 100, reason: "CVD_EV_UP" };',
    '  if (score <= -1.1 && Number(bd.evDown || 0) > 0) return { dir: "DOWN", score: ctx.helpers.round(score * 100) / 100, reason: "CVD_EV_DN" };',
    '  return { dir: "SKIP", score: ctx.helpers.round(score * 100) / 100, reason: "NO_EDGE" };',
    '}'
  ].join('\n');

  function safeParse(s, fb) {
    try { return s ? JSON.parse(s) : fb; } catch (e) { return fb; }
  }
  function escHtml(s) {
    return String(s == null ? '' : s)
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;');
  }
  function fmtNum(v, d) {
    var n = Number(v);
    return isFinite(n) ? n.toFixed(d == null ? 2 : d) : '--';
  }
  function fmtUsd(v) {
    var n = Number(v);
    if (!isFinite(n)) return '0';
    var a = Math.abs(n);
    var sg = n < 0 ? '-' : '';
    if (a >= 1000000) return sg + DOL + (a / 1000000).toFixed(2) + 'M';
    if (a >= 1000) return sg + DOL + (a / 1000).toFixed(1) + 'K';
    return sg + DOL + Math.round(a);
  }
  function fmtShortK(v) {
    var n = Number(v) || 0;
    return n >= 1000 ? Math.round(n / 1000) + 'k' : String(Math.round(n));
  }
  function fmtWls(b) {
    if (!b) return '0/0/0 (0%)';
    var w = Number(b.wins || 0), l = Number(b.losses || 0), sk = Number(b.skips || 0);
    var wr = b.winRatePct != null ? Number(b.winRatePct) : (b.wrPct != null ? Number(b.wrPct) : ((w + l) > 0 ? Math.round((w * 1000) / (w + l)) / 10 : 0));
    return w + '/' + l + '/' + sk + ' (' + wr.toFixed(1) + '%)';
  }

  // ==================== VAL OS v5.0 CONTROLS & TELEMETRY ====================
  function showV5Warn(msg, durationMs) {
    v5WarnMsg = String(msg || '');
    v5WarnUntil = Date.now() + (durationMs || 6000);
    var el = document.getElementById('v5WarnBar');
    if (el) { el.textContent = v5WarnMsg; el.style.display = v5WarnMsg ? 'block' : 'none'; }
  }
  function v5TogglePause() {
    try { VAL.predikV5SetPaused(!v5Paused); refreshV5(); } catch (e) {}
  }
  function v5ToggleKill() {
    try {
      if (v5KillOn) VAL.predikV5ClearKillSwitch();
      else VAL.predikV5TriggerKillSwitch();
      refreshV5();
    } catch (e) {}
  }
  function v5ToggleAwake() {
    try { VAL.predikV5SetKeepAwakeManual(!v5AwakeManual); refreshV5(); } catch (e) {}
  }
  function v5ToggleDim() {
    try { VAL.predikV5SetGentleDim(!v5DimOn, 0.22); refreshV5(); } catch (e) {}
  }
  function v5ToggleCap() {
    try { VAL.predikV5SetScreenCaptureEnabled(!v5CapOn); refreshV5(); } catch (e) {}
  }
  function v5SnapNow() {
    try {
      var r = safeParse(VAL.predikV5TriggerFrameCaptureNow(), {});
      VAL.toast(r.ok ? 'Frame capture queued' : 'Capture unavailable');
    } catch (e) {}
  }
  function v5ToggleArch() {
    try { VAL.predikV5SetArchiveEnabled(!v5ArchOn); refreshV5(); } catch (e) {}
  }
  function v5ToggleSplit() {
    try { VAL.predikV5SetSaveSplitFrame(!v5SplitOn); refreshV5(); } catch (e) {}
  }
  function v5Recal() {
    try { VAL.predikV5ForceRecalibrate(); VAL.toast('Anchor recalibrated'); refreshV5(); } catch (e) {}
  }
  function v5Audit() {
    try { VAL.predikV5TriggerChallengerAudit(); VAL.toast('Challenger Lab audit queued'); } catch (e) {}
  }

  function paintV5Decision(d) {
    if (!d) return;
    var act = String(d.action || d.side || 'WAIT').toUpperCase();
    var actEl = document.getElementById('v5Act');
    actEl.textContent = act;
    actEl.className = act === 'UP' ? 'ok' : (act === 'DOWN' ? 'bad' : ((act === 'DISCONTINUE' || act === 'SKIP') ? 'warn' : 'cy'));
    document.getElementById('v5Stage').textContent = d.sequenceStage || d.stage || '--';
    var remMs = Number(d.remainingToLockMs != null ? d.remainingToLockMs : -1);
    document.getElementById('v5Rem').textContent = remMs >= 0 ? ('t-' + (remMs / 1000).toFixed(1) + 's') : '--';
    document.getElementById('v5Reason').textContent = d.primaryReason || d.reason || 'Monitoring...';
    document.getElementById('v5RoundMeta').textContent = 'R: ' + (d.roundId || '--') + (d.mausam ? (' | ' + d.mausam) : '');
    var lockTag = document.getElementById('v5LockTag');
    lockTag.textContent = d.locked ? 'LOCKED' : 'LIVE';
    lockTag.className = d.locked ? 'ok' : 'dim';
    if (d.mausam) {
      var mp = document.getElementById('v5MausamPill');
      mp.textContent = 'M: ' + d.mausam;
      mp.className = 'pill ' + (d.mausam === 'CLEAR' ? 'pillOk' : (d.mausam === 'STORM' ? 'pillBad' : 'pillWarn'));
    }
  }

  function paintV5Challenger(c) {
    if (!c) return;
    var act = String(c.labAction || c.side || 'SKIP').toUpperCase();
    var el = document.getElementById('v5ChAct');
    el.textContent = act;
    el.className = act === 'UP' ? 'ok' : (act === 'DOWN' ? 'bad' : 'pur');
    document.getElementById('v5ChConf').textContent = (c.confidencePct != null ? fmtNum(c.confidencePct, 0) : '--') + '%';
    document.getElementById('v5ChStage').textContent = c.matchedZoneStage || 'SEED';
    document.getElementById('v5ChRel').textContent = c.relationToMain || '--';
    document.getElementById('v5ChZone').textContent = (c.matchedZoneId || 'NO_ZONE') + (c.matchedRuleLabel ? (' — ' + c.matchedRuleLabel) : '');
  }

  function paintV5(v5) {
    if (!v5 || typeof v5 !== 'object') return;
    lastV5 = v5;
    var ctrl = v5.control || {};
    var chal = v5.challenger || {};
    var arch = v5.archive || {};
    var anchor = arch.anchor || {};
    var ka = v5.keepAwake || {};
    var cap = v5.capture || {};
    var stor = v5.storage || {};

    v5Paused = !!ka.manualPaused || !!ctrl.manualPaused;
    v5KillOn = !!ka.killSwitch || !!ctrl.killSwitch;
    v5AwakeManual = !!ka.manualOverride;
    v5DimOn = !!ka.gentleDimEnabled;
    v5CapOn = cap.screenCaptureEnabled !== false;
    v5ArchOn = arch.archiveEnabled !== false;
    v5SplitOn = !!v5.saveSplitFrame;

    document.getElementById('btnV5Pause').textContent = v5Paused ? 'RESUME V5' : 'PAUSE V5';
    document.getElementById('btnV5Kill').textContent = v5KillOn ? 'CLEAR KILL' : 'KILL';
    document.getElementById('btnV5Kill').className = v5KillOn ? 'warnBtn sm' : 'bad sm';
    document.getElementById('btnV5Awake').className = v5AwakeManual ? 'sm on' : 'alt sm';
    document.getElementById('btnV5Dim').textContent = 'DIM: ' + (v5DimOn ? 'ON' : 'OFF');
    document.getElementById('btnV5Cap').textContent = 'CAP: ' + (v5CapOn ? 'ON' : 'OFF');
    document.getElementById('btnV5Arch').textContent = 'ARCH: ' + (v5ArchOn ? 'ON' : 'OFF');

    var syncEl = document.getElementById('v5SyncPill');
    var sTxt = anchor.status || (v5.predikSynced ? 'PREDIK_ONLY' : 'STANDBY_NO_SYNC');
    syncEl.textContent = sTxt;
    syncEl.className = 'pill ' + (anchor.bothSynced ? 'pillOk' : ((anchor.wrongTab || anchor.obstructed) ? 'pillBad' : 'pillWarn'));

    var tabSec = Number(v5.predikTabSeconds || 10);
    var tabEl = document.getElementById('v5TabPill');
    tabEl.textContent = 'TAB: ' + tabSec + 's';
    tabEl.className = 'pill ' + (v5.predikWrongTab || tabSec !== 10 ? 'pillBad' : 'pillOk');

    var awEl = document.getElementById('v5AwakePill');
    awEl.textContent = 'AWAKE: ' + (ka.active ? 'ON' : 'OFF') + (ka.batteryPct >= 0 ? (' ' + ka.batteryPct + '%') : '');
    awEl.className = 'pill ' + (ka.active ? 'pillOk' : 'alt');

    var capEl = document.getElementById('v5CapPill');
    capEl.textContent = 'CAP: ' + (cap.capturedFrames != null ? cap.capturedFrames : 0);
    capEl.className = 'pill ' + (cap.lastCaptureError ? 'pillWarn' : (cap.apiSupported ? 'pillOk' : 'pillBad'));

    if (v5.lastDecision && (v5.lastDecision.action || v5.lastDecision.side)) {
      paintV5Decision(v5.lastDecision);
    }
    var sb = ctrl.scoreboard || ctrl;
    var ov = sb.overall || ctrl.overallScoreboard || sb.overallScoreboard || null;
    if (ov) document.getElementById('v5MainWls').textContent = fmtWls(ov);
    var bm = sb.byMausam || ctrl.byMausam || null;
    if (bm) {
      var keys = ['CLEAR', 'THIN', 'DRIFT', 'STORM'];
      var mHtml = '';
      for (var i = 0; i < keys.length; i++) {
        var mk = keys[i];
        var b = bm[mk];
        if (!b) continue;
        mHtml += '<div class="kv"><span class="dim">' + mk + ' </span><b>' + (b.wins || 0) + '/' + (b.losses || 0) + '/' + (b.skips || 0) + '</b></div>';
      }
      document.getElementById('v5MausamGrid').innerHTML = mHtml;
    }

    if (v5.lastChallenger && v5.lastChallenger !== null && v5.lastChallenger.labAction) {
      paintV5Challenger(v5.lastChallenger);
    } else if (chal.lastShadowCall && chal.lastShadowCall.labAction) {
      paintV5Challenger(chal.lastShadowCall);
    }
    var cOv = chal.overallShadowScoreboard || null;
    document.getElementById('v5ChWls').textContent = fmtWls(cOv);
    document.getElementById('v5ChOpp').textContent = cOv ? (cOv.oppBeatMainWins || 0) : 0;
    document.getElementById('v5ChV90').textContent = (chal.verified90Zones && chal.verified90Zones.length) || 0;
    document.getElementById('v5ChLeaks').textContent = chal.blockedFutureLeakEvents || 0;
    document.getElementById('v5ChSamples').textContent = chal.totalSamplesAudited || 0;

    var freeGb = arch.freeGb != null && arch.freeGb >= 0 ? arch.freeGb : (stor.freeGb != null ? stor.freeGb : '--');
    document.getElementById('v5ArchLine').textContent =
      'Archive: ' + (arch.savedFrames || 0) + 'f | ' + (arch.savedRounds || 0) + 'r | ' +
      fmtNum(arch.savedMb || 0, 1) + ' MB | Free: ' + freeGb + ' GB | Q:' + (arch.queueDepth || 0);
    var lkEl = document.getElementById('v5ArchLock');
    lkEl.textContent = arch.autoDeleteEnabled ? 'AUTO-DEL: ON' : 'AUTO-DEL: OFF';
    lkEl.className = 'pill ' + (arch.autoDeleteEnabled ? 'pillWarn' : 'pillOk');

    var warns = [];
    if (v5.predikWrongTab) warns.push('WRONG TAB (' + tabSec + 's) — switch Predik back to 10s');
    if (anchor.obstructed) warns.push('WINDOW OBSTRUCTED — keep Predik & aggr.trade visible');
    if (arch.lowSpaceWarning || stor.lowSpaceWarning) warns.push('LOW STORAGE (<1.5 GB) — zero auto-delete active');
    if (ka.warnings && ka.warnings.length) {
      for (var wi = 0; wi < ka.warnings.length; wi++) warns.push(ka.warnings[wi]);
    }
    if (warns.length) {
      showV5Warn(warns.join(' | '), 5000);
    } else if (Date.now() > v5WarnUntil) {
      var wb = document.getElementById('v5WarnBar');
      if (wb) wb.style.display = 'none';
    }
  }

  function refreshV5() {
    try {
      var v5 = safeParse(VAL.predikV5GetStatus(), null);
      if (v5) paintV5(v5);
    } catch (e) {}
  }

  function toggleGemCfg() {
    var el = document.getElementById('gemCfgBox');
    el.style.display = (el.style.display === 'none') ? 'block' : 'none';
  }
  function saveGemCfg() {
    try {
      var key = document.getElementById('gemKeyInput').value.trim();
      var model = document.getElementById('gemModelInput').value.trim() || 'gemini-3.5-flash-lite';
      var res = safeParse(VAL.predikSetGeminiConfig(key, model), {});
      document.getElementById('gemKeyInput').value = '';
      VAL.toast(res.hasKey ? 'Gemini key saved (' + res.model + ')' : 'Model updated');
      toggleGemCfg();
      refreshAll();
    } catch (e) { VAL.toast('Err: ' + e.message); }
  }
  function clearGemCfg() {
    try {
      VAL.predikClearGeminiKey();
      VAL.toast('Gemini key cleared');
      refreshAll();
    } catch (e) {}
  }
  function triggerAutoReview() {
    try {
      var r = safeParse(VAL.predikTriggerGeminiReview(), {});
      VAL.toast(r.ok ? 'Gemini review started...' : (r.error || 'Skipped'));
      refreshAll();
    } catch (e) {}
  }
  function rollbackFormula() {
    try {
      var r = safeParse(VAL.predikRollbackFormula(), {});
      VAL.toast(r.ok ? ('Rolled back to ' + r.rolledBackTo) : (r.error || 'No backup'));
      refreshAll();
    } catch (e) {}
  }

  function sendGeminiCmd() {
    try {
      var prompt = document.getElementById('gemPrompt').value.trim();
      if (!prompt) { VAL.toast('Prompt likho pehle'); return; }
      var attachLoss = document.getElementById('chkLossSnap').checked;
      var attachLive = document.getElementById('chkLiveSnap').checked;
      var imgB64 = '';
      if (attachLive) {
        if (VAL.isScreenCaptureReady()) {
          imgB64 = VAL.captureScreen(0, 0, 1, 1, 65) || '';
        } else {
          VAL.requestScreenCapture();
          VAL.toast('Screen capture permission do, phir dobara send karo');
          return;
        }
      }
      document.getElementById('gemCmdState').textContent = 'RUNNING...';
      var res = safeParse(VAL.predikAskGemini(prompt, imgB64, attachLoss), {});
      if (!res.ok) {
        document.getElementById('gemCmdState').textContent = res.error || 'ERR';
        VAL.toast(res.error || 'Gemini error');
      }
    } catch (e) {
      document.getElementById('gemCmdState').textContent = 'ERR';
    }
  }

  function paintGeminiAction(act, isPending) {
    if (!act) return;
    var box = document.getElementById('gemResultBox');
    box.style.display = 'block';
    var t = act.action || 'REPLY';
    document.getElementById('gemActTag').textContent = t + (act.applied ? ' (APPLIED)' : (isPending ? ' (PENDING)' : ''));
    document.getElementById('gemReplyText').textContent = act.reply || '';
    document.getElementById('gemRootCause').textContent = act.rootCause ? ('ROOT CAUSE: ' + act.rootCause) : '';
    var preview = '';
    if (act.formulaPatch) preview = JSON.stringify(act.formulaPatch, null, 2);
    else if (act.candidateFormula) preview = JSON.stringify(act.candidateFormula, null, 2);
    else if (act.moduleName || act.moduleCode) preview = '// ' + (act.moduleName || 'module.js') + '\n' + (act.moduleCode || '');
    else if (act.uiCard) preview = JSON.stringify(act.uiCard, null, 2);
    else if (act.codeDiff) preview = String(act.codeDiff);
    var pre = document.getElementById('gemPayloadPre');
    if (preview) { pre.style.display = 'block'; pre.textContent = preview; }
    else { pre.style.display = 'none'; }
    var showBtns = !!isPending && !act.applied;
    document.getElementById('btnGemApply').style.display = showBtns ? 'inline-block' : 'none';
    document.getElementById('btnGemDismiss').style.display = showBtns ? 'inline-block' : 'none';
  }

  function applyPendingGem() {
    try {
      var r = safeParse(VAL.predikApplyLastGeminiAction(), {});
      if (r.ok) {
        VAL.toast('Applied! ' + (r.addedCandidate || r.uiCardId || r.name || r.id || 'OK'));
        document.getElementById('btnGemApply').style.display = 'none';
        document.getElementById('btnGemDismiss').style.display = 'none';
        reloadJsModules();
        refreshAll();
      } else {
        VAL.toast('Apply failed: ' + (r.error || 'err'));
      }
    } catch (e) {}
  }
  function dismissPendingGem() {
    try {
      VAL.predikDismissLastGeminiAction();
      document.getElementById('btnGemApply').style.display = 'none';
      document.getElementById('btnGemDismiss').style.display = 'none';
      refreshAll();
    } catch (e) {}
  }

  // ==================== CUSTOM UI CARDS ====================
  function evalCardExpr(expr, ctx) {
    if (!expr) return '--';
    var e = String(expr).trim();
    var flat = {};
    var k;
    if (ctx.snap) { for (k in ctx.snap) { flat[k] = ctx.snap[k]; } }
    if (ctx.bd) { for (k in ctx.bd) { if (flat[k] == null) flat[k] = ctx.bd[k]; } }
    if (flat[e] !== undefined) return flat[e];
    if (e.indexOf('.') >= 0) {
      var parts = e.split('.');
      var cur = ctx;
      for (var i = 0; i < parts.length; i++) {
        if (cur == null) { cur = undefined; break; }
        cur = cur[parts[i]];
      }
      if (cur !== undefined) return cur;
    }
    var low = e.toLowerCase();
    var banned = ['window','document','val','fetch','eval','function','globalthis','constructor','__proto__','localstorage'];
    for (var b = 0; b < banned.length; b++) {
      if (low.indexOf(banned[b]) >= 0) return 'BLOCKED';
    }
    if (!/^[a-zA-Z0-9_.\s+\-*\/()%<>?:=&|!]+$/.test(e)) return 'INVALID';
    try {
      var fn = new Function('s', 'b', 'r', 'with(s){ return (' + e + '); }');
      var v = fn(flat, ctx.bd || {}, ctx.rec || {});
      if (typeof v === 'number' && isFinite(v)) return Math.round(v * 100) / 100;
      return v == null ? '--' : v;
    } catch (err) {
      return '--';
    }
  }

  function paintCustomCards(cards) {
    var wrap = document.getElementById('customCardsWrap');
    var grid = document.getElementById('customCardsGrid');
    if (!cards || !cards.length) { wrap.style.display = 'none'; return; }
    wrap.style.display = 'block';
    document.getElementById('ccCount').textContent = cards.length;
    var ctx = { snap: lastSnap, bd: lastBd, rec: (lastStatus && lastStatus.recorder) || {} };
    var html = '';
    for (var i = 0; i < cards.length; i++) {
      var c = cards[i] || {};
      var val = evalCardExpr(c.expr, ctx);
      var disp = (c.unit === 'USD' && typeof val === 'number') ? fmtUsd(val) : (val + (c.unit ? ' ' + c.unit : ''));
      html += '<div class="ccard">' +
        '<button class="del" data-cid="' + escHtml(c.id || '') + '" onclick="removeCustomCard(this.getAttribute(\'data-cid\'))">&times;</button>' +
        '<div class="dim" style="font-size:9px;padding-right:12px;">' + escHtml(c.title || c.id || 'CARD') + '</div>' +
        '<div class="cy" style="font-size:13px;font-weight:bold;margin-top:2px;">' + escHtml(disp) + '</div>' +
        '<div class="dim" style="font-size:8px;opacity:.6;">' + escHtml(c.expr || '') + '</div>' +
      '</div>';
    }
    grid.innerHTML = html;
  }

  function removeCustomCard(id) {
    try {
      var arr = safeParse(VAL.readFile('ui_cards.json'), []);
      var next = [];
      for (var i = 0; i < arr.length; i++) {
        if (arr[i] && arr[i].id !== id) next.push(arr[i]);
      }
      VAL.saveFile('ui_cards.json', JSON.stringify(next, null, 2));
      paintCustomCards(next);
      VAL.toast('Card removed');
    } catch (e) {}
  }

  // ==================== LIVE JS STRATEGY RUNNER ====================
  function loadJsStats() {
    var fromFile = safeParse(VAL.readFile('js_strat_stats.json'), null);
    if (fromFile && typeof fromFile === 'object') { jsStats = fromFile; return; }
    try { jsStats = safeParse(localStorage.getItem('val_js_strat_stats'), {}) || {}; } catch (e) { jsStats = {}; }
  }
  function saveJsStats() {
    var raw = JSON.stringify(jsStats);
    try { VAL.saveFile('js_strat_stats.json', raw); } catch (e) {}
    try { localStorage.setItem('val_js_strat_stats', raw); } catch (e) {}
  }
  function ensureStatEntry(name) {
    if (!jsStats[name]) jsStats[name] = { enabled: true, wins: 0, losses: 0, skips: 0, netUnits: 0 };
    if (jsStats[name].enabled === undefined) jsStats[name].enabled = true;
    return jsStats[name];
  }

  function buildJsCtx() {
    var rec = (lastStatus && lastStatus.recorder) || {};
    var lab = (lastStatus && lastStatus.lab) || {};
    var mUp = Number((lastSnap && lastSnap.mUp) || (lastStatus && lastStatus.predikMultUp) || (lastBd && lastBd.multUp) || 1.85);
    var mDn = Number((lastSnap && lastSnap.mDn) || (lastStatus && lastStatus.predikMultDown) || (lastBd && lastBd.multDown) || 1.85);
    return {
      snap: lastSnap || {},
      bd: lastBd || {},
      chart: lastChart || {},
      formula: lab.activeFormula || {},
      obs: {
        price: Number(rec.predikPx || (lastSnap && lastSnap.pPx) || 0),
        targetPrice: Number(rec.predikTargetPx || (lastStatus && lastStatus.predikTargetPrice) || 0),
        phase: rec.predikPhase || (lastSnap && lastSnap.pPhase) || 'UNKNOWN',
        remainingMs: Number(rec.predikRemMs != null ? rec.predikRemMs : -1),
        multUp: mUp,
        multDown: mDn,
        recent: (lastStatus && lastStatus.predikRecent) || ''
      },
      multUp: mUp,
      multDown: mDn,
      evUp: Number((lastBd && lastBd.evUp) || 0),
      evDown: Number((lastBd && lastBd.evDown) || 0),
      isWeekend: !!(lastSnap && lastSnap.wknd === 1),
      istHour: Number((lastSnap && lastSnap.istH) || 0),
      helpers: {
        abs: Math.abs,
        min: Math.min,
        max: Math.max,
        round: Math.round,
        clamp: function(v, lo, hi) { return Math.max(lo, Math.min(hi, v)); }
      }
    };
  }

  function compileJsModule(name, code) {
    var m = { name: name, fn: null, err: '', liveDir: 'WAIT', liveScore: 0, liveReason: '' };
    try {
      var wrapped = String(code || '') +
        '\nif (typeof evaluate === "function") return evaluate(ctx);' +
        '\nif (typeof module.exports === "function") return module.exports(ctx);' +
        '\nif (typeof exports.evaluate === "function") return exports.evaluate(ctx);' +
        '\nreturn null;';
      m.fn = new Function('ctx', 'module', 'exports', wrapped);
    } catch (e) {
      m.err = e.message || 'compile_err';
    }
    return m;
  }

  function runOneModule(mod, ctx) {
    if (!mod || !mod.fn) return { dir: 'SKIP', score: 0, reason: mod ? (mod.err || 'NO_FN') : 'NO_FN' };
    try {
      var moduleObj = { exports: null };
      var res = mod.fn(ctx, moduleObj, moduleObj.exports || {});
      mod.err = '';
      if (typeof res === 'string') {
        var d = res.toUpperCase();
        return { dir: (d === 'UP' || d === 'DOWN') ? d : 'SKIP', score: 0, reason: 'STR' };
      }
      if (res && typeof res === 'object') {
        var rd = String(res.dir || 'SKIP').toUpperCase();
        return {
          dir: (rd === 'UP' || rd === 'DOWN') ? rd : 'SKIP',
          score: Number(res.score) || 0,
          reason: String(res.reason || '').slice(0, 48)
        };
      }
      return { dir: 'SKIP', score: 0, reason: 'NO_RET' };
    } catch (e) {
      mod.err = e.message || 'runtime_err';
      return { dir: 'SKIP', score: 0, reason: 'ERR:' + mod.err.slice(0, 32) };
    }
  }

  function reloadJsModules() {
    try {
      var list = safeParse(VAL.predikListHotModules(), []);
      var next = [];
      for (var i = 0; i < list.length; i++) {
        var item = list[i];
        if (!item || !item.name) continue;
        if (!/\.js$/i.test(item.name)) continue;
        var code = VAL.predikReadHotModule(item.name) || '';
        ensureStatEntry(item.name);
        next.push(compileJsModule(item.name, code));
      }
      jsModules = next;
      evalJsLivePreview(true);
      paintJsStrategies();
    } catch (e) {
      document.getElementById('jsRunnerHint').textContent = 'Module load err: ' + e.message;
    }
  }

  function createSampleJs() {
    try {
      var r = safeParse(VAL.predikSaveHotModule('sample_ev_streak.js', SAMPLE_JS_TEMPLATE), {});
      VAL.toast(r.ok ? 'Saved sample_ev_streak.js' : (r.error || 'Save err'));
      reloadJsModules();
    } catch (e) {}
  }

  function toggleJsModule(name) {
    var st = ensureStatEntry(name);
    st.enabled = !st.enabled;
    saveJsStats();
    paintJsStrategies();
  }

  function rollbackJsModule(name) {
    try {
      var r = safeParse(VAL.predikRollbackHotModule(name), {});
      VAL.toast(r.ok ? ('Rolled back ' + name) : (r.error || 'No backup'));
      reloadJsModules();
    } catch (e) {}
  }

  function resetJsStats() {
    for (var k in jsStats) {
      var en = jsStats[k].enabled !== false;
      jsStats[k] = { enabled: en, wins: 0, losses: 0, skips: 0, netUnits: 0 };
    }
    saveJsStats();
    paintJsStrategies();
    VAL.toast('JS strategy stats reset');
  }

  function evalJsLivePreview(force) {
    var now = Date.now();
    if (!force && now - lastJsEvalMs < 1500) return;
    lastJsEvalMs = now;
    if (!jsModules.length) return;
    var ctx = buildJsCtx();
    for (var i = 0; i < jsModules.length; i++) {
      var m = jsModules[i];
      var st = ensureStatEntry(m.name);
      if (!st.enabled) continue;
      var out = runOneModule(m, ctx);
      m.liveDir = out.dir;
      m.liveScore = out.score;
      m.liveReason = out.reason;
    }
    paintJsStrategies();
  }

  function handleJsRoundEvent(evt) {
    if (!evt || !jsModules.length) return;
    var ctx = buildJsCtx();
    if (evt.type === 'LOCK') {
      var rid = evt.roundId || '';
      for (var i = 0; i < jsModules.length; i++) {
        var m = jsModules[i];
        var st = ensureStatEntry(m.name);
        if (!st.enabled) continue;
        var out = runOneModule(m, ctx);
        m.liveDir = out.dir;
        m.liveScore = out.score;
        m.liveReason = out.reason;
        jsPending[m.name] = {
          roundId: rid,
          dir: out.dir,
          score: out.score,
          reason: out.reason,
          multUp: Number(evt.multUp || ctx.multUp || 1.85),
          multDown: Number(evt.multDown || ctx.multDown || 1.85)
        };
      }
      paintJsStrategies();
    } else if (evt.type === 'SETTLE') {
      var actual = String(evt.actualDir || '');
      var dirty = false;
      for (var j = 0; j < jsModules.length; j++) {
        var mod = jsModules[j];
        var p = jsPending[mod.name];
        if (!p || p.roundId !== (evt.roundId || '')) continue;
        delete jsPending[mod.name];
        if (actual === 'VOID') continue;
        var s = ensureStatEntry(mod.name);
        if (p.dir === 'UP' || p.dir === 'DOWN') {
          var effMult = Math.max(1.05, p.dir === 'UP' ? p.multUp : p.multDown);
          if (actual === p.dir) { s.wins++; s.netUnits = Math.round((s.netUnits + effMult - 1) * 100) / 100; }
          else if (actual === 'UP' || actual === 'DOWN') { s.losses++; s.netUnits = Math.round((s.netUnits - 1) * 100) / 100; }
          else { s.skips++; }
        } else {
          s.skips++;
        }
        dirty = true;
      }
      if (dirty) saveJsStats();
      paintJsStrategies();
    }
  }

  function paintJsStrategies() {
    var box = document.getElementById('jsStratList');
    if (!jsModules.length) {
      box.innerHTML = '<div class="dim" style="font-size:10px;">No .js files loaded yet. Tap <b>+ SAMPLE JS</b> or ask Gemini to PATCH_HOT_MODULE.</div>';
      return;
    }
    var html = '';
    for (var i = 0; i < jsModules.length; i++) {
      var m = jsModules[i];
      var st = ensureStatEntry(m.name);
      var res = st.wins + st.losses;
      var wr = res > 0 ? Math.round((st.wins * 1000) / res) / 10 : 0;
      var dc = m.liveDir === 'UP' ? 'ok' : (m.liveDir === 'DOWN' ? 'bad' : 'dim');
      html += '<div class="listItem">' +
        '<div class="row">' +
          '<span><b>' + escHtml(m.name) + '</b> <span class="' + dc + '">[' + escHtml(st.enabled ? m.liveDir : 'OFF') + ']</span></span>' +
          '<span class="wrap" style="margin-top:0;">' +
            '<button class="alt sm" data-mn="' + escHtml(m.name) + '" onclick="toggleJsModule(this.getAttribute(\'data-mn\'))">' + (st.enabled ? 'PAUSE' : 'ENABLE') + '</button>' +
            '<button class="alt sm" data-mn="' + escHtml(m.name) + '" onclick="rollbackJsModule(this.getAttribute(\'data-mn\'))">.bak</button>' +
          '</span>' +
        '</div>' +
        '<div class="row dim" style="margin-top:2px;">' +
          '<span>W/L/S: ' + st.wins + '/' + st.losses + '/' + st.skips + ' (' + wr + '%) | Net: ' + (st.netUnits >= 0 ? '+' : '') + st.netUnits + 'u</span>' +
          '<span>' + escHtml(m.err ? ('ERR: ' + m.err) : (m.liveReason || '')) + '</span>' +
        '</div>' +
      '</div>';
    }
    box.innerHTML = html;
  }

  // ==================== CHART, TAPE & STATUS ====================
  function setTf(tf) {
    currentTf = tf;
    document.getElementById('tf1Btn').className = tf === '1s' ? 'sm on' : 'alt sm';
    document.getElementById('tf5Btn').className = tf === '5s' ? 'sm on' : 'alt sm';
    drawChart();
  }
  function setThresholds(tUsd, lUsd) {
    tapeMinUsd = tUsd; liqMinUsd = lUsd;
    document.getElementById('tapeMinLbl').textContent = fmtShortK(tUsd);
    document.getElementById('liqMinLbl').textContent = fmtShortK(lUsd);
    try { VAL.predikSetTapeThresholds(tUsd, lUsd, -1); } catch (e) {}
    refreshChart();
  }
  function toggleExtraVenues() {
    extraEnabled = !extraEnabled;
    try { VAL.predikSetExtraVenuesEnabled(extraEnabled); } catch (e) {}
    document.getElementById('extraBtn').textContent = 'EXTRA: ' + (extraEnabled ? 'ON' : 'OFF');
    refreshAll();
  }
  function toggleLab() {
    try { VAL.predikSetActive(!labEnabled); setTimeout(refreshAll, 300); } catch (e) {}
  }
  function promoteCand(id) {
    try {
      var r = safeParse(VAL.predikPromoteCandidate(id), {});
      VAL.toast(r.ok ? ('Promoted ' + id) : (r.error || 'err'));
      refreshAll();
    } catch (e) {}
  }
  function scanPredikNow() {
    try {
      var r = safeParse(VAL.predikScanScreenNow(false), {});
      VAL.toast(r.detected ? ('Predik px=' + r.price + ' ' + (r.multUp || '') + '/' + (r.multDown || '')) : 'Predik screen not detected');
    } catch (e) {}
  }
  function toggleAutoSnap() {
    autoSnapOnLock = !autoSnapOnLock;
    try { VAL.predikSetAutoSnapOnLock(autoSnapOnLock); } catch (e) {}
    document.getElementById('btnAutoSnap').textContent = 'LOCK SNAP: ' + (autoSnapOnLock ? 'ON' : 'OFF');
  }
  function reqCaptureOrSnap() {
    try {
      if (VAL.isScreenCaptureReady()) {
        var r = safeParse(VAL.predikSaveForensicSnapshot('manual', 'MANUAL', '', 'Manual user snap', '', '', -1, true), {});
        VAL.toast(r.ok ? 'Snapshot saved!' : 'Snap failed');
      } else {
        VAL.requestScreenCapture();
      }
    } catch (e) {}
  }
  function askLocal() {
    var q = document.getElementById('localPrompt').value.trim();
    if (!q) return;
    var pre = document.getElementById('localReplyPre');
    pre.style.display = 'block';
    pre.textContent = 'Running local inference...';
    try {
      VAL.askLocalBrainAsync('ui_' + Date.now(), 'You are VAL, a concise BTC microstructure assistant.', q, 256, 0.2);
    } catch (e) { pre.textContent = 'Err: ' + e.message; }
  }

  function drawChart() {
    var canvas = document.getElementById('chartCanvas');
    if (!canvas) return;
    var ctx = canvas.getContext('2d');
    var w = canvas.width, h = canvas.height;
    ctx.clearRect(0, 0, w, h);
    ctx.fillStyle = '#030710';
    ctx.fillRect(0, 0, w, h);

    var raw = currentTf === '5s'
      ? (lastChart.bars5s || lastChart.c5s || lastChart.candles5s || [])
      : (lastChart.bars1s || lastChart.c1s || lastChart.candles1s || lastChart.candles || []);

    var candles = [];
    for (var i = 0; i < raw.length; i++) {
      var x = raw[i];
      var o = Number(x.o != null ? x.o : x.open);
      var hi = Number(x.h != null ? x.h : x.high);
      var lo = Number(x.l != null ? x.l : x.low);
      var cl = Number(x.c != null ? x.c : x.close);
      if (isFinite(o) && isFinite(hi) && isFinite(lo) && isFinite(cl) && hi > 0) {
        candles.push({ o: o, h: hi, l: lo, c: cl });
      }
    }

    var tgt = Number((lastStatus && lastStatus.predikTargetPrice) || (lastSnap && lastSnap.pTgt) || 0);
    var minP = Infinity, maxP = -Infinity;
    var j;
    if (candles.length >= 2) {
      for (j = 0; j < candles.length; j++) {
        if (candles[j].l < minP) minP = candles[j].l;
        if (candles[j].h > maxP) maxP = candles[j].h;
      }
    } else if (tickHistory.length >= 2) {
      for (j = 0; j < tickHistory.length; j++) {
        if (tickHistory[j] < minP) minP = tickHistory[j];
        if (tickHistory[j] > maxP) maxP = tickHistory[j];
      }
    } else {
      ctx.fillStyle = '#64748b';
      ctx.font = '12px monospace';
      ctx.fillText('Waiting for live BTC feed candles...', 16, h / 2);
      return;
    }

    if (tgt > 0 && Math.abs(tgt - (minP + maxP) * 0.5) < Math.max(50, (maxP - minP) * 4)) {
      if (tgt < minP) minP = tgt;
      if (tgt > maxP) maxP = tgt;
    }
    var pad = Math.max(0.5, (maxP - minP) * 0.12);
    minP -= pad; maxP += pad;
    var span = Math.max(0.1, maxP - minP);
    function yOf(p) { return h - 10 - ((p - minP) / span) * (h - 22); }

    ctx.strokeStyle = '#0f2036';
    ctx.lineWidth = 1;
    for (var g = 0; g <= 3; g++) {
      var gy = 12 + (g / 3) * (h - 22);
      ctx.beginPath(); ctx.moveTo(0, gy); ctx.lineTo(w, gy); ctx.stroke();
    }

    if (tgt > 0 && tgt >= minP && tgt <= maxP) {
      var ty = yOf(tgt);
      ctx.strokeStyle = '#fbbf24';
      ctx.setLineDash([4, 4]);
      ctx.beginPath(); ctx.moveTo(0, ty); ctx.lineTo(w, ty); ctx.stroke();
      ctx.setLineDash([]);
    }

    if (candles.length >= 2) {
      var n = candles.length;
      var slot = (w - 58) / n;
      var bw = Math.max(2, slot * 0.65);
      for (j = 0; j < n; j++) {
        var cd = candles[j];
        var cx = 6 + j * slot + slot * 0.5;
        var bull = cd.c >= cd.o;
        ctx.strokeStyle = bull ? '#34d399' : '#fb7185';
        ctx.fillStyle = bull ? '#34d399' : '#fb7185';
        ctx.beginPath(); ctx.moveTo(cx, yOf(cd.h)); ctx.lineTo(cx, yOf(cd.l)); ctx.stroke();
        var y1 = yOf(Math.max(cd.o, cd.c)), y2 = yOf(Math.min(cd.o, cd.c));
        ctx.fillRect(cx - bw / 2, y1, bw, Math.max(1.5, y2 - y1));
      }
    } else {
      ctx.strokeStyle = '#00e5ff';
      ctx.lineWidth = 1.6;
      ctx.beginPath();
      for (j = 0; j < tickHistory.length; j++) {
        var lx = 6 + (j / (tickHistory.length - 1)) * (w - 64);
        var ly = yOf(tickHistory[j]);
        if (j === 0) ctx.moveTo(lx, ly); else ctx.lineTo(lx, ly);
      }
      ctx.stroke();
    }

    ctx.fillStyle = '#94a3b8';
    ctx.font = '10px monospace';
    ctx.fillText(maxP.toFixed(1), w - 54, 14);
    ctx.fillText(minP.toFixed(1), w - 54, h - 6);
  }

  function paintTape(cObj) {
    var tape = cObj.tape || cObj.trades || [];
    var liqs = cObj.liqs || cObj.liquidations || [];
    var tHtml = '';
    for (var i = tape.length - 1; i >= 0 && i >= tape.length - 18; i--) {
      var t = tape[i] || {};
      var side = String(t.side || t.dir || '').toUpperCase();
      var isBuy = (t.buy != null) ? !!t.buy : ((t.isBuy != null) ? !!t.isBuy : side.indexOf('B') === 0);
      var usd = Number(t.usd || t.notional || t.val || 0);
      tHtml += '<div class="tRow"><span class="' + (isBuy ? 'ok' : 'bad') + '">' + (isBuy ? 'B ' : 'S ') + escHtml(fmtUsd(usd)) + '</span><span class="dim">' + escHtml(t.venue || t.v || '') + ' ' + fmtNum(t.px || t.price, 1) + '</span></div>';
    }
    document.getElementById('tapeBox').innerHTML = tHtml || '<span class="dim">Waiting for prints...</span>';

    var lHtml = '';
    for (var j = liqs.length - 1; j >= 0 && j >= liqs.length - 12; j--) {
      var l = liqs[j] || {};
      var lTag = l.buy != null ? (l.buy ? 'SHORT' : 'LONG') : String(l.side || l.dir || 'LIQ').toUpperCase().slice(0, 5);
      var lUsd = Number(l.usd || l.notional || l.val || 0);
      lHtml += '<div class="tRow"><span class="warn">' + escHtml(lTag) + ' ' + escHtml(fmtUsd(lUsd)) + '</span><span class="dim">' + escHtml(l.venue || l.v || '') + '</span></div>';
    }
    document.getElementById('liqBox').innerHTML = lHtml || '<span class="dim">No large liqs</span>';
  }

  function refreshChart() {
    try {
      var res = safeParse(VAL.predikGetChartAndTape(100, 60, 30, 15, tapeMinUsd, liqMinUsd), {});
      if (res && typeof res === 'object') {
        lastChart = res;
        drawChart();
        paintTape(res);
      }
    } catch (e) {}
  }

  function paintSnap(d) {
    if (!d) return;
    lastSnap = d;
    var px = Number(d.px || 0);
    if (px > 0) {
      tickHistory.push(px);
      if (tickHistory.length > 100) tickHistory.shift();
    }
    var pill = document.getElementById('pFeedPill');
    pill.textContent = d.valid ? ('LIVE ' + (d.extraConn != null ? '+' + d.extraConn : '')) : (d.invR || 'WAIT');
    pill.className = 'pill ' + (d.valid ? 'ok' : 'bad');
    document.getElementById('pPx').textContent = px > 0 ? px.toFixed(1) : '--';
    if (d.pTgt > 0) document.getElementById('pTgt').textContent = Number(d.pTgt).toFixed(1);
    if (d.pPhase && d.pPhase !== 'UNKNOWN') document.getElementById('pPhase').textContent = d.pPhase;
    if (d.pRem >= 0) document.getElementById('pRem').textContent = Math.max(0, Math.round(d.pRem / 1000)) + 's';
    var fl = [];
    if (d.abs && d.abs !== 'NONE') fl.push(d.abs);
    if (d.fake && d.fake !== 'NONE') fl.push(d.fake);
    if (d.jump) fl.push('JUMP');
    document.getElementById('pFlag').textContent = fl.length ? fl.join(',') : 'NONE';
    evalJsLivePreview(false);
    if (lastStatus && lastStatus.lab && lastStatus.lab.uiCards && lastStatus.lab.uiCards.length) {
      paintCustomCards(lastStatus.lab.uiCards);
    }
  }

  function paintBreakdown(bd) {
    if (!bd) return;
    lastBd = bd;
    document.getElementById('mUp').textContent = bd.multUp != null ? fmtNum(bd.multUp, 2) : '--';
    document.getElementById('mDn').textContent = bd.multDown != null ? fmtNum(bd.multDown, 2) : '--';
    document.getElementById('beUp').textContent = bd.beUp != null ? fmtNum(bd.beUp, 1) : '--';
    document.getElementById('beDn').textContent = bd.beDown != null ? fmtNum(bd.beDown, 1) : '--';
    document.getElementById('pUp').textContent = bd.pUp != null ? fmtNum(bd.pUp * 100, 1) : '--';
    document.getElementById('pDn').textContent = bd.pDown != null ? fmtNum(bd.pDown * 100, 1) : '--';
    var eu = Number(bd.evUp);
    var ed = Number(bd.evDown);
    var elEu = document.getElementById('evUp');
    var elEd = document.getElementById('evDn');
    elEu.textContent = isFinite(eu) ? ((eu >= 0 ? '+' : '') + (eu * 100).toFixed(1) + '%') : '--';
    elEu.className = isFinite(eu) ? (eu >= 0 ? 'ok' : 'bad') : 'dim';
    elEd.textContent = isFinite(ed) ? ((ed >= 0 ? '+' : '') + (ed * 100).toFixed(1) + '%') : '--';
    elEd.className = isFinite(ed) ? (ed >= 0 ? 'ok' : 'bad') : 'dim';

    var pairs = [
      ['TOT', bd.total], ['MIN', bd.minReq], ['CVD3', bd.sCvd3], ['BST', bd.sBurst1500],
      ['OBI', bd.sObi], ['OFI', bd.sOfiZ], ['PULL', bd.sPull], ['ADD', bd.sAdd],
      ['FILL', bd.sFill], ['LIQ', bd.sLiq], ['ABS', bd.sAbs], ['FAKE', bd.sFake],
      ['C1s', bd.sCandle], ['C5s', bd.sCandle5], ['GAP', bd.sGap]
    ];
    var html = '';
    for (var i = 0; i < pairs.length; i++) {
      var v = Number(pairs[i][1]);
      if (!isFinite(v)) continue;
      var cls = v > 0.05 ? 'ok' : (v < -0.05 ? 'bad' : 'dim');
      html += '<div class="kv"><span class="dim">' + pairs[i][0] + ' </span><b class="' + cls + '">' + v.toFixed(2) + '</b></div>';
    }
    document.getElementById('bdGrid').innerHTML = html;
  }

  function refreshAll() {
    try {
      var s = safeParse(VAL.getSystemStats(), null);
      if (s) {
        document.getElementById('sysBar').textContent =
          'RAM ' + s.freeRamMb + 'MB | BAT ' + s.battery + '% (' + s.batteryTempC + 'C) | ACC:' + (s.accessibility ? 'ON' : 'OFF') + ' | SVC:' + (s.coreService ? 'ON' : 'OFF');
      }
      var b = safeParse(VAL.getBrainStatus(), null);
      if (b) {
        document.getElementById('brainStatLbl').textContent =
          b.running ? ('Local Brain: ' + (b.ready ? 'READY' : 'LOADING') + ' (' + b.model + ')') : ('Local Brain: OFF (' + b.modelsDir + ')');
      }
      var p = safeParse(VAL.predikGetStatus(), null);
      if (!p) return;
      lastStatus = p;
      labEnabled = !!p.labEnabled;
      extraEnabled = p.extraVenuesEnabled !== false;
      autoSnapOnLock = !!p.autoSnapOnLock;
      tapeMinUsd = Number(p.tapeMinUsd || tapeMinUsd);
      liqMinUsd = Number(p.liqMinUsd || liqMinUsd);
      document.getElementById('pToggle').textContent = labEnabled ? 'PAUSE' : 'START';
      document.getElementById('extraBtn').textContent = 'EXTRA: ' + (extraEnabled ? 'ON' : 'OFF');
      document.getElementById('btnAutoSnap').textContent = 'LOCK SNAP: ' + (autoSnapOnLock ? 'ON' : 'OFF');
      document.getElementById('tapeMinLbl').textContent = fmtShortK(tapeMinUsd);
      document.getElementById('liqMinLbl').textContent = fmtShortK(liqMinUsd);

      if (p.v5) paintV5(p.v5);
      else refreshV5();

      if (p.snapshot) paintSnap(p.snapshot);
      if (p.venueStates) {
        var vHtml = '';
        for (var vk in p.venueStates) {
          var st = String(p.venueStates[vk]);
          var ok = st.indexOf('OK:') === 0;
          vHtml += '<span class="pill ' + (ok ? 'ok' : 'bad') + '">' + escHtml(vk) + ':' + (ok ? 'OK' : 'OFF') + '</span>';
        }
        document.getElementById('venueBadges').innerHTML = vHtml;
      }
      var recStr = p.predikRecent || (p.recorder && p.recorder.predikRecent) || '';
      if (recStr) {
        var rh = '';
        for (var ri = 0; ri < recStr.length; ri++) {
          var ch = recStr.charAt(ri);
          if (ch === 'U') rh += '<span class="chipU">&uarr;</span> ';
          else if (ch === 'D') rh += '<span class="chipD">&darr;</span> ';
        }
        document.getElementById('recentChips').innerHTML = rh || '--';
      }
      if (p.lab) {
        var l = p.lab;
        document.getElementById('fIdLbl').textContent = (l.activeFormula && l.activeFormula.id) || 'base_v1';
        document.getElementById('pPhase').textContent = l.phase || '--';
        document.getElementById('pSig').textContent = (l.lastSignalDir || 'WAIT') + ' (' + (l.lastSignalScore || 0) + ')';
        document.getElementById('pEvt').textContent = l.lastRoundEvent || '';
        document.getElementById('gemKeyBadge').textContent = l.hasGeminiKey ? ('[KEY: ON | ' + l.geminiModel + ']') : '[KEY: MISSING]';
        document.getElementById('gemCmdState').textContent = l.commandInFlight ? 'RUNNING...' : (l.lastCommandStatus || 'IDLE');
        document.getElementById('btnRollback').style.display = l.hasFormulaBackup ? 'inline-block' : 'none';
        if (l.activeStats && l.activeStats.overall) {
          var o = l.activeStats.overall;
          document.getElementById('pWls').textContent = o.wins + '/' + o.losses + '/' + o.skips + ' (' + o.wrPct + '%)';
          document.getElementById('pNet').textContent = (o.netUnits >= 0 ? '+' : '') + o.netUnits + 'u';
        }
        if (l.liveBreakdown) paintBreakdown(l.liveBreakdown);
        if (l.pendingGeminiAction) paintGeminiAction(l.pendingGeminiAction, true);
        paintCustomCards(l.uiCards || []);
        var cands = l.candidates || [];
        var chHtml = '';
        for (var ci = 0; ci < cands.length; ci++) {
          var cd = cands[ci];
          var ov = cd.overall || {};
          chHtml += '<div class="listItem row">' +
            '<span><b>' + escHtml(cd.id) + '</b> (' + escHtml(cd.status) + ') ' + (ov.wins || 0) + '/' + (ov.losses || 0) + ' ' + (ov.wrPct || 0) + '%</span>' +
            '<button class="good sm" data-cid="' + escHtml(cd.id) + '" onclick="promoteCand(this.getAttribute(\'data-cid\'))">PROMOTE</button>' +
          '</div>';
        }
        document.getElementById('candList').innerHTML = chHtml;
      }
    } catch (e) {
      document.getElementById('sysBar').textContent = 'Bridge err: ' + e.message;
    }
  }

  try {
    VAL.notifyBootOk();
    loadJsStats();
    reloadJsModules();
    window.addEventListener('val:predik_snapshot', function(e) { paintSnap(e.detail); });
    window.addEventListener('val:predik_round', function(e) {
      handleJsRoundEvent(e.detail);
      refreshAll();
    });
    window.addEventListener('val:v5_decision', function(e) { paintV5Decision(e.detail); });
    window.addEventListener('val:v5_challenger', function(e) { paintV5Challenger(e.detail); });
    window.addEventListener('val:v5_round_settled', function(e) { refreshV5(); });
    window.addEventListener('val:v5_keepawake', function(e) {
      if (e.detail) {
        var awEl = document.getElementById('v5AwakePill');
        awEl.textContent = 'AWAKE: ' + (e.detail.active ? 'ON' : 'OFF') + (e.detail.batteryPct >= 0 ? (' ' + e.detail.batteryPct + '%') : '');
        awEl.className = 'pill ' + (e.detail.active ? 'pillOk' : 'alt');
      }
    });
    window.addEventListener('val:v5_warning', function(e) {
      var d = e.detail || {};
      var msg = d.message || (d.warnings ? d.warnings.join(', ') : (d.type || 'WARNING'));
      showV5Warn(msg, 6000);
    });
    window.addEventListener('val:gemini_command', function(e) {
      var d = e.detail || {};
      document.getElementById('gemCmdState').textContent = d.ok ? 'DONE' : (d.error || 'ERR');
      if (d.ok && d.action) {
        var isPend = !d.action.applied && (['UPDATE_FORMULA','QUEUE_CANDIDATE','PATCH_HOT_MODULE','PATCH_UI_CARD'].indexOf(String(d.action.action).toUpperCase()) >= 0);
        paintGeminiAction(d.action, isPend);
        if (d.action.applied) reloadJsModules();
        refreshAll();
      } else if (d.error) {
        VAL.toast('Gemini: ' + d.error);
      }
    });
    window.addEventListener('val:local_brain_result', function(e) {
      var d = e.detail || {};
      var pre = document.getElementById('localReplyPre');
      pre.style.display = 'block';
      pre.textContent = d.ok ? (d.reply + ' (' + d.ms + 'ms)') : ('ERR: ' + (d.error || 'failed'));
    });
    window.addEventListener('val:modules_changed', function() { reloadJsModules(); });
    refreshAll();
    refreshChart();
    setInterval(refreshAll, 2000);
    setInterval(refreshChart, 1500);
  } catch (e) {
    document.getElementById('sysBar').textContent = 'Boot err: ' + e.message;
  }
</script>
</body>
</html>
    """.trimIndent()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installCrashLogger()

        try {
            runCatching { captureShareIntent(intent) }

            brain = LocalBrainManager(this)
            db = VALDatabase(this)
            wsManager = VALWebSocketManager { ev, payload -> dispatchEvent(ev, payload) }
            voiceEngine = VALVoiceEngine(this) { ev, payload -> dispatchEvent(ev, payload) }
            radarEngine = VALRadarEngine { ev, payload -> dispatchEvent(ev, payload) }
            screenVision = VALScreenVision(this)
            alarmScheduler = VALAlarmScheduler(this)
            overlayManager = VALOverlayManager(this) { ev, payload -> dispatchEvent(ev, payload) }
            sensorEngine = VALSensorEngine(this) { ev, payload -> dispatchEvent(ev, payload) }

            VALNotificationService.onNotificationEvent = { ev, payload -> dispatchEvent(ev, payload) }
            VALAlarmReceiver.onAlarmFired = { payload -> dispatchEvent("val:alarm", payload) }
            VALCoreService.onPredikSnapshot = { json ->
                if (isActivityVisible) {
                    dispatchEvent("val:predik_snapshot", json)
                }
            }
            VALCoreService.onPredikRoundEvent = { json ->
                dispatchEvent("val:predik_round", json)
            }

            VALCoreService.onFreezeCallback = {
                runCatching { brain.unloadModel() }
                runCatching { wsManager.closeAll() }
                runCatching { voiceEngine.shutdown() }
                runCatching { radarEngine.stopUdpListener() }
                runCatching { screenVision.release() }
                runCatching { sensorEngine.stopAll() }
                runCatching { overlayManager.hide() }
                mainHandler.post { closeAllAgentTabs() }
                dispatchEvent("val:safe_freeze", """{"status":"frozen"}""")
            }

            val root = FrameLayout(this).apply {
                setBackgroundColor(Color.BLACK)
            }

            // 1. Primary Hardware-Accelerated WebView
            webView = WebView(this).apply {
                setBackgroundColor(Color.BLACK)
                setLayerType(View.LAYER_TYPE_HARDWARE, null)
                configureWebSettings(settings)
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        evalJs("window.dispatchEvent(new CustomEvent('val:recover'));")
                        if (bootPending && bootFatalErrors == 0) {
                            view?.evaluateJavascript(
                                "(function(){return !!(document.body && document.body.innerHTML.trim().length > 0);})()"
                            ) { res ->
                                if (res == "true") confirmBootOk()
                            }
                        }
                    }

                    override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                        runOnUiThread {
                            logConsole("WebView renderer crashed — triggering auto-rollback")
                            rollbackFromWatchdog()
                        }
                        return true
                    }
                }
                webChromeClient = object : WebChromeClient() {
                    override fun onPermissionRequest(request: PermissionRequest) {
                        runOnUiThread { request.grant(request.resources) }
                    }

                    override fun onConsoleMessage(cm: ConsoleMessage): Boolean {
                        val msg = "[${cm.messageLevel()}] L${cm.lineNumber()}: ${cm.message()}"
                        if (bootPending && cm.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                            bootFatalErrors++
                        }
                        runOnUiThread { logConsole(msg) }
                        return true
                    }

                    override fun onShowFileChooser(
                        webView: WebView?,
                        filePathCallback: ValueCallback<Array<Uri>>?,
                        fileChooserParams: FileChooserParams?
                    ): Boolean {
                        this@MainActivity.filePathCallback?.onReceiveValue(null)
                        this@MainActivity.filePathCallback = filePathCallback
                        return try {
                            val intent = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = "*/*"
                            }
                            @Suppress("DEPRECATION")
                            startActivityForResult(intent, REQ_FILE_CHOOSER)
                            true
                        } catch (_: Exception) {
                            this@MainActivity.filePathCallback = null
                            false
                        }
                    }
                }
            }

            bridge = VALBridge(
                context = this,
                brain = brain,
                db = db,
                wsManager = wsManager,
                voiceEngine = voiceEngine,
                radarEngine = radarEngine,
                screenVision = screenVision,
                alarmScheduler = alarmScheduler,
                overlayManager = overlayManager,
                sensorEngine = sensorEngine,
                onApplyLiveHtml = { code -> applyLiveHtmlInternal(code) },
                onBootOk = { confirmBootOk() },
                onEvalJs = { js -> evalJs(js) },
                onDispatchEvent = { ev, payload -> dispatchEvent(ev, payload) },
                onAgentAction = { action, tabId, payload -> handleAgentAction(action, tabId, payload) },
                onRequestScreenCapture = { requestScreenCaptureInternal() },
                onAuthenticate = { title, subtitle -> authenticateInternal(title, subtitle) },
                onGetLastShare = { lastSharedJson }
            )

            webView.addJavascriptInterface(bridge, "VAL")
            webView.addJavascriptInterface(ContinuousVaultBridge(), "VAL_REC")

            root.addView(
                webView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )

            // 2. Multi-Tab Floating / Headless Web Agent Layer
            agentLayer = FrameLayout(this)
            root.addView(
                agentLayer,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )

            // 3. Crash-Proof Native Code Drawer (HTML / FORMULA / HOT MODULES)
            drawerLayout = buildCodeDrawer()
            drawerLayout.visibility = View.GONE
            root.addView(
                drawerLayout,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )

            // 4. Top-Right </> Floating Button
            fabBtn = TextView(this).apply {
                text = "</>"
                setTextColor(Color.parseColor("#00E5FF"))
                textSize = 14f
                typeface = Typeface.MONOSPACE
                setBackgroundColor(Color.parseColor("#AA0B1320"))
                setPadding(24, 14, 24, 14)
                setOnClickListener { openDrawer() }
            }
            val fabParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = 28
                rightMargin = 28
            }
            root.addView(fabBtn, fabParams)

            setContentView(root)

            window.decorView.post { runCatching { enableImmersiveFullscreen() } }
            runCatching { requestBasicPermissions() }
            loadCurrentLiveHtml()

            val crashFile = File(filesDir, "last_crash.txt")
            if (crashFile.exists() && crashFile.length() > 0) {
                logConsole("PREV CRASH:\n" + crashFile.readText().take(400))
            }

            mainHandler.postDelayed({
                startCoreServiceSafe()
                mainHandler.postDelayed({
                    if (isActivityVisible && !isFinishing && !isDestroyed) {
                        runCatching { VALCoreService.attachKeepAwakeActivity(this) }
                    }
                }, 700L)
            }, 1200L)
        } catch (t: Throwable) {
            saveCrashText(t)
            showCrashScreen(t)
        }
    }

    override fun onStart() {
        super.onStart()
        isActivityVisible = true
        runCatching { VALCoreService.attachKeepAwakeActivity(this) }
    }

    override fun onStop() {
        isActivityVisible = false
        runCatching { VALCoreService.detachKeepAwakeActivity(this) }
        super.onStop()
    }

    private fun installCrashLogger() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            saveCrashText(throwable)
            prev?.uncaughtException(thread, throwable)
        }
    }

    private fun saveCrashText(t: Throwable) {
        runCatching {
            val sw = StringWriter()
            t.printStackTrace(PrintWriter(sw))
            File(filesDir, "last_crash.txt").writeText(sw.toString())
        }
    }

    private fun showCrashScreen(t: Throwable) {
        val sw = StringWriter()
        t.printStackTrace(PrintWriter(sw))
        val trace = sw.toString()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B0F19"))
            setPadding(32, 48, 32, 32)
        }
        val title = TextView(this).apply {
            text = "VAL OS SAFE-BOOT CRASH REPORT"
            setTextColor(Color.parseColor("#FF5252"))
            textSize = 18f
            typeface = Typeface.MONOSPACE
        }
        val copyBtn = Button(this).apply {
            text = "COPY ERROR"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#0284C7"))
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("VAL_CRASH", trace))
                Toast.makeText(this@MainActivity, "Crash log copied!", Toast.LENGTH_SHORT).show()
            }
        }
        val scroll = ScrollView(this)
        val body = TextView(this).apply {
            text = trace
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setPadding(0, 20, 0, 20)
        }
        scroll.addView(body)
        root.addView(title)
        root.addView(copyBtn)
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        runCatching { captureShareIntent(intent) }
        if (lastSharedJson != "{}") {
            dispatchEvent("val:share", lastSharedJson)
        }
    }

    private fun captureShareIntent(intent: Intent?) {
        intent ?: return
        if (intent.action == Intent.ACTION_SEND) {
            val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: ""
            val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT) ?: ""
            val streamUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            }
            val obj = JSONObject().apply {
                put("type", intent.type ?: "text/plain")
                put("subject", subject)
                put("text", text)
                put("uri", streamUri?.toString() ?: "")
                put("time", System.currentTimeMillis())
            }
            lastSharedJson = obj.toString()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebSettings(s: WebSettings) {
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.allowFileAccess = true
        s.allowContentAccess = true
        s.mediaPlaybackRequiresUserGesture = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        s.cacheMode = WebSettings.LOAD_DEFAULT
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureAgentWebSettings(s: WebSettings) {
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.allowFileAccess = false
        s.allowContentAccess = false
        s.mediaPlaybackRequiresUserGesture = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        s.cacheMode = WebSettings.LOAD_DEFAULT
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
    }

    // ==================== 5-SEC BOOT WATCHDOG ====================
    private fun startBootWatchdog() {
        cancelBootWatchdog()
        bootPending = true
        bootFatalErrors = 0
        bootWatchdogRunnable = Runnable {
            if (bootPending) {
                logConsole("5-sec Boot Watchdog triggered — rolling back!")
                rollbackFromWatchdog()
            }
        }
        mainHandler.postDelayed(bootWatchdogRunnable!!, 5000L)
    }

    private fun confirmBootOk() {
        mainHandler.post {
            bootPending = false
            cancelBootWatchdog()
        }
    }

    private fun cancelBootWatchdog() {
        bootWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        bootWatchdogRunnable = null
    }

    private fun rollbackFromWatchdog() {
        bootPending = false
        cancelBootWatchdog()
        val files = getUndoDir().listFiles()?.sortedByDescending { it.name }
        if (!files.isNullOrEmpty()) {
            val prev = files.first()
            val code = prev.readText()
            prev.delete()
            getLiveHtmlFile().writeText(code)
            webView.loadDataWithBaseURL("https://val.local/", code, "text/html", "UTF-8", null)
            Toast.makeText(this, "VAL Watchdog: Auto-rolled back!", Toast.LENGTH_LONG).show()
        } else {
            webView.loadDataWithBaseURL("https://val.local/", defaultHtml, "text/html", "UTF-8", null)
        }
    }

    // ==================== MULTI-TAB FLOATING WEB AGENT ====================
    private fun handleAgentAction(action: String, tabId: String, payload: String): String {
        val id = tabId.ifBlank { "default" }
        return when (action) {
            "open" -> {
                mainHandler.post {
                    val wv = agentTabs[id] ?: WebView(this).apply {
                        setLayerType(View.LAYER_TYPE_HARDWARE, null)
                        configureAgentWebSettings(settings)
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor("#0B1320"))
                            setStroke(3, Color.parseColor("#00E5FF"))
                            cornerRadius = 18f
                        }
                        setPadding(4, 4, 4, 4)
                        webViewClient = object : WebViewClient() {
                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                val ev = JSONObject().put("id", id).put("url", url ?: "").toString()
                                dispatchEvent("val:agent_loaded", ev)
                            }
                        }
                        visibility = View.GONE
                        val lp = FrameLayout.LayoutParams(900, 650).apply {
                            leftMargin = 80
                            topMargin = 100
                        }
                        agentLayer.addView(this, lp)
                        agentTabs[id] = this
                    }
                    if (payload.startsWith("html:")) {
                        wv.loadDataWithBaseURL("https://val.agent/", payload.removePrefix("html:"), "text/html", "UTF-8", null)
                    } else {
                        wv.loadUrl(payload)
                    }
                }
                "OK"
            }
            "show" -> {
                mainHandler.post {
                    val wv = agentTabs[id] ?: return@post
                    val parts = payload.split(",").mapNotNull { it.trim().toIntOrNull() }
                    val x = parts.getOrElse(0) { 80 }
                    val y = parts.getOrElse(1) { 100 }
                    val w = parts.getOrElse(2) { 960 }.coerceAtLeast(200)
                    val h = parts.getOrElse(3) { 640 }.coerceAtLeast(160)
                    val lp = FrameLayout.LayoutParams(w, h).apply {
                        leftMargin = x.coerceAtLeast(0)
                        topMargin = y.coerceAtLeast(0)
                    }
                    wv.layoutParams = lp
                    wv.visibility = View.VISIBLE
                    wv.bringToFront()
                }
                "OK"
            }
            "hide" -> {
                mainHandler.post { agentTabs[id]?.visibility = View.GONE }
                "OK"
            }
            "eval" -> {
                mainHandler.post {
                    val wv = agentTabs[id] ?: return@post
                    wv.evaluateJavascript(payload) { res ->
                        val ev = JSONObject().put("id", id).put("result", res ?: "null").toString()
                        dispatchEvent("val:agent_eval", ev)
                    }
                }
                "OK"
            }
            "close" -> {
                mainHandler.post {
                    agentTabs.remove(id)?.let { wv ->
                        agentLayer.removeView(wv)
                        runCatching { wv.stopLoading(); wv.loadUrl("about:blank"); wv.destroy() }
                    }
                }
                "OK"
            }
            "list" -> {
                val arr = JSONArray()
                agentTabs.keys.forEach { arr.put(it) }
                arr.toString()
            }
            else -> "ERROR: Unknown action"
        }
    }

    private fun closeAllAgentTabs() {
        val ids = agentTabs.keys.toList()
        ids.forEach { id ->
            agentTabs.remove(id)?.let { wv ->
                if (::agentLayer.isInitialized) agentLayer.removeView(wv)
                runCatching { wv.stopLoading(); wv.destroy() }
            }
        }
    }

    // ==================== SCREEN VISION & FILE PICKER RESULTS ====================
    private fun requestScreenCaptureInternal(): Boolean {
        return try {
            mainHandler.post {
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                @Suppress("DEPRECATION")
                startActivityForResult(mpm.createScreenCaptureIntent(), REQ_SCREEN_CAPTURE)
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_FILE_CHOOSER -> {
                val cb = filePathCallback
                filePathCallback = null
                if (cb == null) return
                val results = WebChromeClient.FileChooserParams.parseResult(resultCode, data)
                cb.onReceiveValue(results)
            }
            REQ_SCREEN_CAPTURE -> {
                if (resultCode == RESULT_OK && data != null) {
                    VALCoreService.onProjectionReady = {
                        mainHandler.post {
                            runCatching {
                                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                                val mp = mpm.getMediaProjection(resultCode, data)
                                if (mp != null) {
                                    screenVision.attachProjection(mp)
                                    dispatchEvent("val:screen_ready", """{"ready":true}""")
                                } else {
                                    dispatchEvent("val:screen_ready", """{"ready":false}""")
                                }
                            }.onFailure {
                                dispatchEvent("val:screen_ready", JSONObject().put("ready", false).put("error", it.message).toString())
                            }
                        }
                    }
                    val svcIntent = Intent(this, VALCoreService::class.java).apply {
                        action = VALCoreService.ACTION_ENABLE_PROJECTION
                    }
                    runCatching {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svcIntent)
                        else startService(svcIntent)
                    }
                } else {
                    dispatchEvent("val:screen_ready", """{"ready":false,"denied":true}""")
                }
            }
        }
    }

    // ==================== BIOMETRIC / PIN SECURITY GATE ====================
    private fun authenticateInternal(title: String, subtitle: String) {
        mainHandler.post {
            runCatching {
                val builder = BiometricPrompt.Builder(this)
                    .setTitle(title)
                    .setSubtitle(subtitle)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    builder.setAllowedAuthenticators(
                        BiometricManager.Authenticators.BIOMETRIC_WEAK or
                            BiometricManager.Authenticators.DEVICE_CREDENTIAL
                    )
                } else {
                    @Suppress("DEPRECATION")
                    builder.setDeviceCredentialAllowed(true)
                }
                val prompt = builder.build()
                prompt.authenticate(
                    CancellationSignal(),
                    mainExecutor,
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                            dispatchEvent("val:auth_result", """{"success":true}""")
                        }

                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                            dispatchEvent(
                                "val:auth_result",
                                JSONObject().put("success", false).put("error", errString?.toString() ?: "error").toString()
                            )
                        }

                        override fun onAuthenticationFailed() {
                            dispatchEvent("val:auth_result", """{"success":false,"error":"mismatch"}""")
                        }
                    }
                )
            }.onFailure {
                dispatchEvent(
                    "val:auth_result",
                    JSONObject().put("success", false).put("error", it.message ?: "unavailable").toString()
                )
            }
        }
    }

    // ==================== CORE SERVICE, PERMISSIONS & FULLSCREEN ====================
    private fun startCoreServiceSafe() {
        runCatching {
            val intent = Intent(this, VALCoreService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
            else startService(intent)
        }.onFailure {
            logConsole("CoreService skipped: ${it.message}")
        }
    }

    private fun requestBasicPermissions() {
        val perms = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CAMERA
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 1001)
        }
    }

    private fun enableImmersiveFullscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
        }
    }

    // ==================== VAULT STORAGE & UNDO ====================
    private fun hasAllFilesAccess(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()
    }

    private fun getBaseVaultDir(): File {
        val dir = if (hasAllFilesAccess()) {
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "VAL_OS")
        } else {
            filesDir
        }
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun getLiveHtmlFile(): File = File(getBaseVaultDir(), "val_live_index.html")

    private fun getUndoDir(): File {
        val dir = File(getBaseVaultDir(), "undo_history")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun saveUndoSnapshot(currentCode: String) {
        if (currentCode.isBlank()) return
        runCatching {
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
            File(getUndoDir(), "undo_$ts.html").writeText(currentCode)
            val all = getUndoDir().listFiles()?.sortedBy { it.name } ?: return
            if (all.size > 10) {
                all.take(all.size - 10).forEach { it.delete() }
            }
        }
    }

    private fun applyLiveHtmlInternal(code: String): Boolean {
        return try {
            val liveFile = getLiveHtmlFile()
            if (liveFile.exists()) saveUndoSnapshot(liveFile.readText())
            liveFile.writeText(code)
            runOnUiThread {
                startBootWatchdog()
                webView.loadDataWithBaseURL("https://val.local/", code, "text/html", "UTF-8", null)
                logConsole("Applied live HTML (${code.length} chars) | Watchdog armed")
            }
            true
        } catch (e: Exception) {
            runOnUiThread { logConsole("Apply error: ${e.message}") }
            false
        }
    }

    private fun loadCurrentLiveHtml() {
        val liveFile = getLiveHtmlFile()
        val html = if (liveFile.exists() && liveFile.length() > 20) {
            liveFile.readText()
        } else {
            defaultHtml
        }
        startBootWatchdog()
        webView.loadDataWithBaseURL("https://val.local/", html, "text/html", "UTF-8", null)
    }

    // ==================== NATIVE CODE DRAWER (HTML / FORMULA / MOD / V5 LOG) ====================
    private fun buildCodeDrawer(): LinearLayout {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F2070B14"))
            setPadding(20, 28, 20, 20)
        }

        val barScroll = HorizontalScrollView(this)
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        fun mkBtn(label: String, colorHex: String, onClick: () -> Unit): Button {
            return Button(this).apply {
                text = label
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor(colorHex))
                textSize = 12f
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = 10 }
                layoutParams = lp
                setOnClickListener { onClick() }
            }
        }

        bar.addView(mkBtn("HTML", "#0E7490") { loadHtmlIntoDrawer() })
        bar.addView(mkBtn("FORMULA", "#6D28D9") { loadFormulaIntoDrawer() })
        bar.addView(mkBtn("MOD", "#0F766E") { openModulePicker() })
        bar.addView(mkBtn("V5 LOG", "#1D4ED8") {
            drawerMode = "HTML"
            val dump = runCatching { JSONObject(VALCoreService.getV5StatusJson()).toString(2) }
                .getOrElse { VALCoreService.getV5StatusJson() }
            codeEditor.setText(dump)
            logConsole("[V5 LOG] Snapshot loaded — tap COPY to inspect")
        })
        bar.addView(mkBtn("UNDO", "#334155") { performUndo() })
        bar.addView(mkBtn("COPY", "#1E3A5F") {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("VAL_CODE", codeEditor.text.toString()))
            Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
        })
        bar.addView(mkBtn("PASTE", "#1E3A5F") {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val txt = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() ?: ""
            if (txt.isNotEmpty()) {
                codeEditor.setText(txt)
                Toast.makeText(this, "Pasted ${txt.length} chars", Toast.LENGTH_SHORT).show()
            }
        })
        bar.addView(mkBtn("APPLY", "#0284C7") { applyFromDrawer() })
        bar.addView(mkBtn("CRASH LOG", "#7C2D12") {
            val f = File(filesDir, "last_crash.txt")
            codeEditor.setText(if (f.exists()) f.readText() else "No crash log recorded.")
        })
        bar.addView(mkBtn("RESET", "#991B1B") {
            drawerMode = "HTML"
            applyLiveHtmlInternal(defaultHtml)
            codeEditor.setText(defaultHtml)
            closeDrawer()
        })
        bar.addView(mkBtn("X", "#475569") { closeDrawer() })

        barScroll.addView(bar)
        container.addView(barScroll)

        codeEditor = EditText(this).apply {
            setTextColor(Color.parseColor("#E2E8F0"))
            setBackgroundColor(Color.parseColor("#0F172A"))
            typeface = Typeface.MONOSPACE
            textSize = 12f
            gravity = Gravity.TOP or Gravity.START
            setPadding(16, 16, 16, 16)
        }
        val editorLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ).apply { topMargin = 14; bottomMargin = 12 }
        container.addView(codeEditor, editorLp)

        consoleText = TextView(this).apply {
            setTextColor(Color.parseColor("#38BDF8"))
            setBackgroundColor(Color.parseColor("#020617"))
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setPadding(14, 10, 14, 10)
            maxLines = 4
            text = "VAL Microkernel v5.0 Console Ready"
        }
        container.addView(
            consoleText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        return container
    }

    private fun loadHtmlIntoDrawer() {
        drawerMode = "HTML"
        val liveFile = getLiveHtmlFile()
        codeEditor.setText(if (liveFile.exists()) liveFile.readText() else defaultHtml)
        val undoCount = getUndoDir().listFiles()?.size ?: 0
        logConsole("[HTML] ${liveFile.absolutePath} | Undo slots: $undoCount/10")
    }

    private fun loadFormulaIntoDrawer() {
        drawerMode = "FORMULA"
        val txt = VALCoreService.getActiveFormulaJson()
        codeEditor.setText(txt)
        logConsole("[FORMULA] Active formula.json (APPLY validates + saves .bak | UNDO rolls back)")
    }

    private fun openModulePicker() {
        val arr = runCatching { JSONArray(VALCoreService.listHotModulesJson()) }.getOrDefault(JSONArray())
        val names = ArrayList<String>()
        names.add("+ NEW MODULE (.js / .json)")
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val n = item.optString("name", "")
            if (n.isNotEmpty()) names.add(n)
        }
        AlertDialog.Builder(this)
            .setTitle("VAL Hot Modules")
            .setItems(names.toTypedArray()) { _, which ->
                if (which == 0) {
                    promptNewModuleName()
                } else {
                    val chosen = names[which]
                    activeModuleName = chosen
                    drawerMode = "MODULE"
                    codeEditor.setText(VALCoreService.readHotModule(chosen))
                    logConsole("[MODULE] $chosen (APPLY saves + hot-reloads JS runner | UNDO restores .bak)")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptNewModuleName() {
        val input = EditText(this).apply {
            hint = "my_edge.js"
            setText("my_edge.js")
        }
        AlertDialog.Builder(this)
            .setTitle("New Hot Module (.js / .json)")
            .setView(input)
            .setPositiveButton("CREATE") { _, _ ->
                val raw = input.text?.toString()?.trim().orEmpty()
                val clean = raw.replace(Regex("[^a-zA-Z0-9_.-]"), "_").ifBlank { "my_edge.js" }
                val finalName = if (clean.contains('.')) clean else "$clean.js"
                activeModuleName = finalName
                drawerMode = "MODULE"
                codeEditor.setText(sampleStrategyJs)
                logConsole("[MODULE] Draft: $finalName (tap APPLY to save & run live)")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun applyFromDrawer() {
        val code = codeEditor.text.toString()
        when (drawerMode) {
            "FORMULA" -> {
                val res = runCatching { JSONObject(VALCoreService.applyFormulaJson(code)) }.getOrDefault(JSONObject())
                if (res.optBoolean("ok", false)) {
                    logConsole("[FORMULA] Applied id=${res.optString("id")}")
                    Toast.makeText(this, "Formula Applied!", Toast.LENGTH_SHORT).show()
                } else {
                    logConsole("[FORMULA] ERR: ${res.optString("error", "invalid")}")
                    Toast.makeText(this, "Formula Error: ${res.optString("error")}", Toast.LENGTH_LONG).show()
                }
            }
            "MODULE" -> {
                val res = runCatching { JSONObject(VALCoreService.saveHotModule(activeModuleName, code)) }.getOrDefault(JSONObject())
                if (res.optBoolean("ok", false)) {
                    logConsole("[MODULE] Saved $activeModuleName (${res.optInt("size")}B)")
                    dispatchEvent("val:modules_changed", JSONObject().put("name", activeModuleName).toString())
                    Toast.makeText(this, "Module Saved & Reloaded!", Toast.LENGTH_SHORT).show()
                } else {
                    logConsole("[MODULE] ERR: ${res.optString("error")}")
                    Toast.makeText(this, "Save Error: ${res.optString("error")}", Toast.LENGTH_LONG).show()
                }
            }
            else -> {
                if (applyLiveHtmlInternal(code)) {
                    closeDrawer()
                    Toast.makeText(this, "VAL OS Updated", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun openDrawer() {
        loadHtmlIntoDrawer()
        drawerLayout.visibility = View.VISIBLE
        fabBtn.visibility = View.GONE
    }

    private fun closeDrawer() {
        drawerLayout.visibility = View.GONE
        fabBtn.visibility = View.VISIBLE
        runCatching { enableImmersiveFullscreen() }
    }

    private fun performUndo() {
        when (drawerMode) {
            "FORMULA" -> {
                val res = runCatching { JSONObject(VALCoreService.rollbackFormula()) }.getOrDefault(JSONObject())
                if (res.optBoolean("ok", false)) {
                    codeEditor.setText(VALCoreService.getActiveFormulaJson())
                    logConsole("[FORMULA] Rolled back to ${res.optString("rolledBackTo")}")
                    Toast.makeText(this, "Formula Rolled Back", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "No formula backup", Toast.LENGTH_SHORT).show()
                }
            }
            "MODULE" -> {
                val res = runCatching { JSONObject(VALCoreService.rollbackHotModule(activeModuleName)) }.getOrDefault(JSONObject())
                if (res.optBoolean("ok", false)) {
                    codeEditor.setText(VALCoreService.readHotModule(activeModuleName))
                    dispatchEvent("val:modules_changed", JSONObject().put("name", activeModuleName).toString())
                    logConsole("[MODULE] Restored $activeModuleName.bak")
                    Toast.makeText(this, "Module Restored", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "No module .bak", Toast.LENGTH_SHORT).show()
                }
            }
            else -> {
                val files = getUndoDir().listFiles()?.sortedByDescending { it.name }
                if (files.isNullOrEmpty()) {
                    Toast.makeText(this, "No undo history", Toast.LENGTH_SHORT).show()
                    return
                }
                val latest = files.first()
                val prevCode = latest.readText()
                latest.delete()
                getLiveHtmlFile().writeText(prevCode)
                codeEditor.setText(prevCode)
                webView.loadDataWithBaseURL("https://val.local/", prevCode, "text/html", "UTF-8", null)
                Toast.makeText(this, "Rolled back", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun logConsole(msg: String) {
        if (::consoleText.isInitialized) {
            consoleText.text = msg
        }
    }

    private fun dispatchEvent(eventName: String, jsonPayload: String) {
        if (isDestroyed || isFinishing) return
        val safeName = eventName.replace("'", "")
        val payload = jsonPayload.ifBlank { "{}" }
        val quoted = JSONObject.quote(payload)
        evalJs("window.dispatchEvent(new CustomEvent('$safeName',{detail:JSON.parse($quoted)}));")
    }

    private fun evalJs(js: String) {
        runOnUiThread {
            if (::webView.isInitialized && !isDestroyed && !isFinishing) {
                webView.evaluateJavascript(js, null)
            }
        }
    }

    private inner class ContinuousVaultBridge {
        private fun getRecDir(): File {
            val dir = if (hasAllFilesAccess()) {
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "VAL_OS_CONTINUOUS")
            } else {
                File(filesDir, "VAL_OS_CONTINUOUS")
            }
            if (!dir.exists()) dir.mkdirs()
            return dir
        }

        @JavascriptInterface
        fun pushState(json: String): Boolean {
            return try {
                val dir = getRecDir()
                File(dir, "val_continuous_latest.json").writeText(json)
                File(dir, "events_1s.jsonl").appendText(json.replace("\n", " ") + "\n")
                true
            } catch (e: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun getLatestState(): String {
            return try {
                val f = File(getRecDir(), "val_continuous_latest.json")
                if (f.exists()) f.readText() else ""
            } catch (e: Exception) {
                ""
            }
        }
    }

    override fun onDestroy() {
        isActivityVisible = false
        runCatching { VALCoreService.detachKeepAwakeActivity(this) }
        VALCoreService.onPredikSnapshot = null
        VALCoreService.onPredikRoundEvent = null
        cancelBootWatchdog()
        runCatching { filePathCallback?.onReceiveValue(null); filePathCallback = null }
        runCatching { closeAllAgentTabs() }
        if (::bridge.isInitialized) runCatching { bridge.shutdown() }
        if (::wsManager.isInitialized) runCatching { wsManager.closeAll() }
        if (::voiceEngine.isInitialized) runCatching { voiceEngine.shutdown() }
        if (::radarEngine.isInitialized) runCatching { radarEngine.stopUdpListener() }
        if (::screenVision.isInitialized) runCatching { screenVision.release() }
        if (::sensorEngine.isInitialized) runCatching { sensorEngine.stopAll() }
        if (::overlayManager.isInitialized) runCatching { overlayManager.hide() }
        if (::brain.isInitialized) runCatching { brain.unloadModel() }
        if (::db.isInitialized) runCatching { db.closeAll() }
        super.onDestroy()
    }
}
