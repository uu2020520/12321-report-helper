package com.report12321.app.ui

import android.annotation.SuppressLint
import android.os.Bundle
import android.util.Log
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ProgressBar
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.report12321.app.R
import com.report12321.app.service.AutoFillAccessibilityService
import com.report12321.app.util.ReportHelperNotifier
import com.report12321.app.util.SystemBarInsets
import org.json.JSONObject
import org.json.JSONTokener

class WebReportActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var progressBar: ProgressBar

    private val assistRunnable = Runnable { runJsAssist() }
    private var assistAttempt = 0
    private var assistFinished = false

    private val phoneNumber by lazy { intent.getStringExtra(EXTRA_PHONE).orEmpty() }
    private val smsContent by lazy { intent.getStringExtra(EXTRA_CONTENT).orEmpty() }
    private val receiveTime by lazy { intent.getStringExtra(EXTRA_TIME).orEmpty() }

    /** 举报来源："sms" 或 "call"，决定打开哪个表单页、填哪些字段 */
    private val source by lazy { intent.getStringExtra(EXTRA_SOURCE).orEmpty() }
    private val isCallReport by lazy { source == "call" }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_web_report)

        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        toolbar.setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
        toolbar.setNavigationOnClickListener { finish() }

        // 系统栏适配：顶部让 Toolbar 延伸到状态栏下方，底部避开手势导航条
        SystemBarInsets.applyTopPadding(toolbar)
        SystemBarInsets.applyBottomPadding(findViewById(R.id.root_layout))
        SystemBarInsets.setStatusBarColor(window, this, R.color.primary, lightIcons = false)

        progressBar = findViewById(R.id.progress_bar)
        webView = findViewById(R.id.web_view)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            loadWithOverviewMode = true
            useWideViewPort = true
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progressBar.progress = newProgress
                progressBar.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                scheduleJsAssist()
            }
        }

        if (savedInstanceState == null) {
            // 直接打开对应类型的表单页：电话举报走 notifyMobilePhone，短信走 notifyMobileSms
            webView.loadUrl(AutoFillAccessibilityService.formUrl(source))
        } else {
            webView.restoreState(savedInstanceState)
        }

        val target = if (isCallReport) "骚扰电话" else "垃圾短信"
        Toast.makeText(this, "页面打开后会自动尝试填入${target}的举报信息", Toast.LENGTH_LONG).show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        webView.saveState(outState)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        webView.removeCallbacks(assistRunnable)
        ReportHelperNotifier.dismiss(this)
        super.onDestroy()
    }

    override fun onBackPressed() {
        if (webView.canGoBack()) {
            webView.goBack()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    /**
     * 开始（或重新开始）JS 填表尝试
     *
     * 页面每次加载完成都会调用，因此这里重置计数与状态。
     */
    private fun scheduleJsAssist() {
        assistAttempt = 0
        assistFinished = false
        webView.removeCallbacks(assistRunnable)
        webView.postDelayed(assistRunnable, ASSIST_FIRST_DELAY_MS)
    }

    private fun runJsAssist() {
        if (assistFinished || isFinishing || isDestroyed) return

        val script = buildAssistScript(
            phone = phoneNumber,
            content = smsContent,
            time = receiveTime,
            isCall = isCallReport
        )

        webView.evaluateJavascript(script) { raw ->
            val state = AssistState.parse(raw)
            Log.d(TAG, "JS 填表尝试 ${assistAttempt + 1}: $state")
            if (state != null && state.phone && state.content) {
                finishAssist(state)
            } else {
                retryOrFinish(state)
            }
        }
    }

    private fun retryOrFinish(state: AssistState?) {
        if (assistFinished) return
        assistAttempt++
        if (assistAttempt >= MAX_ASSIST_ATTEMPTS) {
            finishAssist(state)
        } else {
            webView.postDelayed(assistRunnable, ASSIST_RETRY_DELAY_MS)
        }
    }

    private fun finishAssist(state: AssistState?) {
        if (assistFinished) return
        assistFinished = true
        webView.removeCallbacks(assistRunnable)
        Toast.makeText(this, buildAssistMessage(state), Toast.LENGTH_LONG).show()
    }

    private fun buildAssistMessage(state: AssistState?): String {
        if (state == null) {
            return "未能读取填写页状态，请用侧边助手或通知栏复制内容手动填写"
        }
        val numberLabel = if (isCallReport) "骚扰号码" else "发送方号码"
        val contentLabel = if (isCallReport) "骚扰内容" else "短信内容"
        return when {
            state.phone && state.content ->
                if (state.time) "已自动填入${numberLabel}、${contentLabel}和接收时间，请补充手机号与验证码后提交"
                else "已自动填入${numberLabel}和${contentLabel}，请补充手机号、接收时间和验证码后提交"
            state.phone -> "已填入${numberLabel}，请手动粘贴${contentLabel}"
            state.content -> "已填入${contentLabel}，请手动填写${numberLabel}"
            else -> "未能自动识别填写页，请用侧边助手或通知栏复制内容手动填写"
        }
    }

    /**
     * JS 填表结果
     */
    private data class AssistState(
        val phone: Boolean,
        val content: Boolean,
        val time: Boolean,
        val href: String,
        /** 号码实际填入的字段标识（占位符/name/id），用于排查填错位置 */
        val phoneTarget: String = ""
    ) {
        companion object {
            fun parse(raw: String?): AssistState? {
                if (raw.isNullOrBlank() || raw == "null") return null
                return try {
                    // evaluateJavascript 返回的是 JSON 编码后的值。
                    // 脚本用 return JSON.stringify(...) 返回的是字符串，
                    // 所以这里拿到的是带引号的 JSON 字符串，需要再解开一层。
                    val unwrapped = JSONTokener(raw).nextValue()
                    val obj = when (unwrapped) {
                        is JSONObject -> unwrapped
                        is String -> JSONObject(unwrapped)
                        else -> return null
                    }
                    AssistState(
                        phone = obj.optBoolean("phoneFilled", false),
                        content = obj.optBoolean("contentFilled", false),
                        time = obj.optBoolean("timeFilled", false),
                        href = obj.optString("href", ""),
                        phoneTarget = obj.optString("phoneTarget", "")
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "解析填表结果失败: $raw", e)
                    null
                }
            }
        }
    }

    private fun buildAssistScript(
        phone: String,
        content: String,
        time: String,
        isCall: Boolean
    ): String {
        val phoneJson = JSONObject.quote(phone)
        val contentJson = JSONObject.quote(content)
        val timeJson = JSONObject.quote(time)

        return """
            (function() {
              const data = {
                phone: $phoneJson,
                content: $contentJson,
                time: $timeJson,
                isCall: $isCall
              };

              function visible(el) {
                if (!el) return false;
                const rect = el.getBoundingClientRect();
                const style = window.getComputedStyle(el);
                return rect.width > 0 && rect.height > 0 && style.visibility !== 'hidden' && style.display !== 'none';
              }

              function textOf(el) {
                return ((el && (el.innerText || el.textContent || el.value || el.placeholder || el.getAttribute('aria-label'))) || '').trim();
              }

              function allElements() {
                return Array.from(document.querySelectorAll('button,a,input,textarea,select,div,span,p,li'));
              }

              function clickText(candidates, reject) {
                const nodes = allElements().filter(visible);
                for (const wanted of candidates) {
                  const matched = nodes
                    .filter(el => textOf(el).includes(wanted))
                    .filter(el => !reject || !reject(textOf(el)));
                  matched.sort((a, b) => {
                    const ac = ['BUTTON', 'A'].includes(a.tagName) ? 1 : 0;
                    const bc = ['BUTTON', 'A'].includes(b.tagName) ? 1 : 0;
                    return bc - ac;
                  });
                  const target = matched[0];
                  if (target) {
                    target.click();
                    return true;
                  }
                }
                return false;
              }

              function setValue(el, value) {
                if (!el || value == null || value === '') return false;
                el.focus && el.focus();
                const proto = el.tagName === 'TEXTAREA'
                  ? window.HTMLTextAreaElement.prototype
                  : window.HTMLInputElement.prototype;
                const descriptor = Object.getOwnPropertyDescriptor(proto, 'value');
                if (descriptor && descriptor.set) {
                  descriptor.set.call(el, value);
                } else {
                  el.value = value;
                }
                el.dispatchEvent(new Event('input', { bubbles: true }));
                el.dispatchEvent(new Event('change', { bubbles: true }));
                el.dispatchEvent(new Event('blur', { bubbles: true }));
                return true;
              }

              function formControls() {
                return Array.from(document.querySelectorAll('input,textarea')).filter(visible);
              }

              // 只取元素自身的直接文本，不含子元素文本。
              // 这样表单大容器的 innerText（包含所有字段名）就不会被误当成某个字段的标签。
              function ownText(el) {
                let t = '';
                for (let i = 0; i < el.childNodes.length; i++) {
                  const n = el.childNodes[i];
                  if (n.nodeType === 3) t += n.textContent;
                }
                return t.replace(/\s+/g, ' ').trim();
              }

              // 这些字段绝不能填：验证码、本人手机号等
              const EXCLUDE_WORDS = [
                '验证码', '图形码', '后面的字符', '短信码', '语音码',
                '手机号', '手机号码', '您的号码', '我的号码', '联系方式', '密码'
              ];

              function describe(el) {
                if (!el) return '';
                return (el.placeholder || el.getAttribute('aria-label') || el.name || el.id || '').trim();
              }

              function isExcluded(el) {
                const own = [el.placeholder || '', el.getAttribute('aria-label') || '', el.name || '', el.id || ''].join(' ');
                if (EXCLUDE_WORDS.some(k => own.includes(k))) return true;
                // 紧邻的前一个元素若是「验证码」「我的号码」这类标签，同样排除
                const prev = el.previousElementSibling;
                if (prev) {
                  const t = ownText(prev) || textOf(prev).slice(0, 20);
                  if (EXCLUDE_WORDS.some(k => t.includes(k))) return true;
                }
                return false;
              }

              // 候选标签：只认「自身直接文本」非空且短的节点。
              // 表单大容器的直接文本通常是空白，因此会被自动排除；
              // 而 <label>号码 <input></label> 这种包裹写法仍能取到「号码」。
              function labelCandidates() {
                return allElements().filter(visible).filter(el => {
                  const t = ownText(el);
                  return t.length > 0 && t.length <= 24;
                });
              }

              // 找与标签几何位置最接近的输入框（移动端表单基本是纵向排列）
              function controlNearLabel(label) {
                const lr = label.getBoundingClientRect();
                const scored = [];
                for (const el of formControls()) {
                  const r = el.getBoundingClientRect();
                  const dy = r.top - lr.top;
                  if (dy < -40 || dy > 90) continue;
                  scored.push({ el: el, cost: Math.abs(dy) + Math.abs(r.left - lr.left) * 0.15 });
                }
                scored.sort(function(a, b) { return a.cost - b.cost; });
                return scored.length ? scored[0].el : null;
              }

              // 按 id / name 精确查找（12321 表单的字段名，实测于 m.12321.cn/harass）
              function byIdOrName(ids) {
                for (const id of ids) {
                  const hit = formControls().find(function(el) {
                    return (el.id === id || el.name === id) && !isExcluded(el);
                  });
                  if (hit) return hit;
                }
                return null;
              }

              /**
               * 选出要填的控件：
               * 1) id / name 精确匹配（最可靠，不受文案变化影响）
               * 2) 占位符匹配
               * 3) 标签文本 + 几何邻近
               * 全程排除验证码/本人手机号等字段
               */
              function pickControl(ids, labelKeywords, placeholderKeywords) {
                const byId = byIdOrName(ids || []);
                if (byId) return byId;

                for (const k of placeholderKeywords) {
                  const hit = formControls().find(function(el) {
                    return (el.placeholder || '').includes(k) && !isExcluded(el);
                  });
                  if (hit) return hit;
                }

                const labels = labelCandidates();
                for (const k of labelKeywords) {
                  for (const lb of labels) {
                    const lt = ownText(lb);
                    if (!lt.includes(k)) continue;
                    // 标签本身是「验证码」「我的号码」等，直接跳过
                    if (EXCLUDE_WORDS.some(function(x) { return lt.includes(x); })) continue;
                    const ctrl = controlNearLabel(lb);
                    if (ctrl && !isExcluded(ctrl)) return ctrl;
                  }
                }
                return null;
              }

              // 正常情况已直接进入对应表单页，不需要再点入口；
              // 若被重定向回首页，则按类型点正确的入口（此前写死短信入口，电话举报会走错）。
              const onHome = location.pathname === '/' || location.pathname === '';
              if (onHome) {
                const entries = data.isCall
                  ? ['投诉非应邀商业电话', '骚扰电话', '非应邀商业电话']
                  : ['投诉非应邀商业短信', '垃圾短信', '非应邀商业短信'];
                clickText(entries, function(t) {
                  return t.includes('违法') || t.includes('举报指南') || t.includes('轰炸');
                });
              }
              clickText(['我同意'], function(t) { return t.includes('不同意'); });

              // 12321 表单的真实字段名（实测 m.12321.cn/harass）：
              // 骚扰来电号码 = vsmsPhone / sms_phone
              // 投诉内容     = vCon / sms_content（textarea，没有 placeholder）
              // 骚扰来电时间 = datetime_value / called_time
              const PHONE_IDS = ['vsmsPhone', 'sms_phone'];
              const CONTENT_IDS = ['vCon', 'sms_content'];
              const TIME_IDS = ['datetime_value', 'called_time'];

              // 末尾的 '号码' 是兜底：标签里只要带「号码」且不含排除词就填（「您的手机号」已被排除）
              const phoneLabels = data.isCall
                ? ['骚扰来电号码', '骚扰电话号码', '骚扰号码', '来电号码', '被举报号码', '对方号码', '号码']
                : ['发送方号码', '发送垃圾短信的号码', '垃圾短信的号码'];
              const phonePlaceholders = data.isCall
                ? ['填写您要投诉的电话号码', '骚扰来电号码', '骚扰电话号码', '来电号码']
                : ['发送垃圾短信的号码', '发送方号码'];
              const contentLabels = data.isCall
                ? ['骚扰内容', '投诉内容', '举报内容', '描述', '详细', '说明']
                : ['长按粘贴短信内容', '短信内容', '投诉内容', '举报内容'];
              const contentPlaceholders = data.isCall
                ? ['骚扰内容', '投诉内容']
                : ['短信内容', '内容至少15个字', '长按粘贴短信内容'];
              const timeLabels = data.isCall
                ? ['骚扰来电时间', '来电时间', '骚扰时间', '通话时间']
                : ['短信接收时间', '接收时间', '收到时间'];

              const phoneCtrl = pickControl(PHONE_IDS, phoneLabels, phonePlaceholders);
              const phoneFilled = phoneCtrl ? setValue(phoneCtrl, data.phone) : false;

              let contentCtrl = pickControl(CONTENT_IDS, contentLabels, contentPlaceholders);
              if (!contentCtrl) {
                // 兜底：内容框通常没有 placeholder，页面里若只有一个 textarea 就用它
                const areas = formControls().filter(function(el) {
                  return el.tagName === 'TEXTAREA' && !isExcluded(el);
                });
                if (areas.length === 1) contentCtrl = areas[0];
              }
              const contentFilled = contentCtrl ? setValue(contentCtrl, data.content) : false;

              let timeFilled = false;
              if (data.time) {
                const normalized = data.time.replace(/-/g, '/').slice(0, 16);
                const timeCtrl = pickControl(TIME_IDS, timeLabels, ['请选择']);
                timeFilled = timeCtrl ? setValue(timeCtrl, normalized) : false;
              }

              // phoneTarget / contentTarget 会写进日志，便于排查"填到了哪个字段"
              return JSON.stringify({
                phoneFilled: phoneFilled,
                contentFilled: contentFilled,
                timeFilled: timeFilled,
                phoneTarget: describe(phoneCtrl),
                contentTarget: describe(contentCtrl),
                href: location.href
              });
            })();
        """.trimIndent()
    }

    companion object {
        private const val TAG = "WebReportActivity"

        const val EXTRA_PHONE = "extra_phone"
        const val EXTRA_CONTENT = "extra_content"
        const val EXTRA_TIME = "extra_time"
        const val EXTRA_SOURCE = "extra_source"

        private const val MAX_ASSIST_ATTEMPTS = 6
        private const val ASSIST_FIRST_DELAY_MS = 600L
        private const val ASSIST_RETRY_DELAY_MS = 1500L
    }
}
