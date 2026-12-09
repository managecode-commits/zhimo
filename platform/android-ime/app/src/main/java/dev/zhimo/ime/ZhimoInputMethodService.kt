// Copyright © 2026 立方田 <managecode@gmail.com>
package dev.zhimo.ime

import android.annotation.SuppressLint
import android.inputmethodservice.InputMethodService
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.InputType
import android.text.Spannable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray

class ZhimoInputMethodService : InputMethodService() {
    private data class EditorIdentity(
        val packageName: String?,
        val fieldId: Int,
        val inputType: Int,
    )

    private var handle = 0L
    private val uiHandler = Handler(Looper.getMainLooper())
    private val engineWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    // Separate handler: lifecycle removal of visual callbacks must not lose worker completion.
    private val engineMain = Handler(Looper.getMainLooper())
    private val inputQueue = OrderedInputQueue({ engineWorker.execute(it) }, { engineMain.post(it) })
    private lateinit var modeIndicator: TextView
    private lateinit var candidates: LinearLayout
    private lateinit var topRow: FrameLayout
    private lateinit var candidateStrip: LinearLayout
    private var toolbar: View? = null
    private var navigationInsetBottom = 0
    private lateinit var candidateExpandKey: Button
    private lateinit var keyboardRows: LinearLayout
    private var spaceKey: Button? = null
    private var handwritingPanel: HandwritingPanel? = null
    private var keyPreview: PopupWindow? = null
    private var t9ContentSignature: String? = null
    private var viewStyleSignature: String? = null
    private var candidateRevision = 0L
    private var speechRecognizer: SpeechRecognizer? = null
    private var recognizerIsOnDevice: Boolean? = null
    private var acceptingSpeechResults = false
    private val offlineDictation by lazy { OfflineDictation(this) }
    private var passwordScope = false
    private var keyboardTextSize = KeyboardTextSize.STANDARD
    private fun isLandscape(): Boolean = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    override fun onEvaluateFullscreenMode(): Boolean = false
    private var learningAllowed = true
    private var nativeCandidatePage = 0
    private var nativeHasNextPage = false
    private var deleteRepeat: Runnable? = null
    private var nativeRimeAvailable = false
    private var hasComposition = false
    // Chinese preedit belongs to the keyboard, never to the target editor.
    private var localPreedit = ""
    private var nineKeyPinyin = false
    private var segmentationKey: Button? = null
    private var t9Sidebar: LinearLayout? = null
    private var pinyinReadings = emptyList<String>()
    private var selectedPinyinReading: String? = null
    private var keyboardPage = KeyboardPage.TEXT
    private var emojiCategory = "常用"
    private var emojiReturnPage = KeyboardPage.TEXT
    private var emojiRecentSnapshot: List<String>? = null
    private var chineseSymbols = true
    private var symbolPage = 0
    private var candidatePanelExpanded = false
    private var candidatePanelPage = 0
    private var lastCandidates = JSONArray()
    private var keyboardStateInitialized = false
    private var activeEditorIdentity: EditorIdentity? = null
    private var shiftState = ShiftState.LOWER
    private val uppercase: Boolean get() = shiftState.isUppercase
    private var lastCommittedDigit = false
    private var oneHandMode = OneHandMode.CENTER
    private var keyboardSize = KeyboardSize.STANDARD
    private var highContrast = false
    private val feedback by lazy { KeyboardFeedbackController(this) }
    private var voiceState = VoiceState.IDLE
        set(value) {
            field = value
            feedback.muted = value == VoiceState.LISTENING || value == VoiceState.PROCESSING
        }
    private var speechPreparing = false
    private var speechMeter = ""
    private var speechPartial = ""
    private var systemSpeechLanguage = "zh-CN"
    private var pendingSpeech: String? = null
    private var pendingSpeechEditor: EditorIdentity? = null

    private enum class VoiceState {
        IDLE,
        LISTENING,
        PROCESSING,
        ERROR,
    }

    override fun onCreate() {
        super.onCreate()
        val rime = runCatching { RimeAssets.prepare(this) }.getOrElse {
            RimeAssets.Directories(
                java.io.File(filesDir, "rime/shared-unavailable"),
                java.io.File(filesDir, "rime/user-unavailable"),
            )
        }
        handle = NativeIme.create(filesDir.absolutePath, rime.shared.absolutePath, rime.user.absolutePath)
        nativeRimeAvailable = NativeIme.capabilities() and NativeIme.CAP_NATIVE_LIBRIME != 0L &&
            NativeIme.switchEngine(handle, "rime") == 0
    }

    override fun onDestroy() {
        inputQueue.invalidate()
        feedback.close()
        offlineDictation.close()
        handwritingPanel?.dispose()
        acceptingSpeechResults = false
        speechRecognizer?.cancel()
        speechRecognizer?.destroy()
        speechRecognizer = null
        recognizerIsOnDevice = null
        keyPreview?.dismiss()
        keyPreview = null
        uiHandler.removeCallbacksAndMessages(null)
        inputQueue.dispatch {
            if (handle != 0L) {
                NativeIme.flush(handle)
                NativeIme.destroy(handle)
                handle = 0
            }
            engineWorker.shutdown()
        }
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        offlineDictation.trimMemory()
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        handwritingPanel?.dispose()
        super.onStartInput(attribute, restarting)
        val preferences = getSharedPreferences("zhimo", MODE_PRIVATE)
        keyboardTextSize = KeyboardTextSize.fromStored(preferences.getString("keyboard_text_size", null))
        highContrast = preferences.getBoolean("high_contrast", false)
        val editorIdentity = EditorIdentity(
            packageName = attribute?.packageName,
            fieldId = attribute?.fieldId ?: 0,
            inputType = attribute?.inputType ?: InputType.TYPE_CLASS_TEXT,
        )
        val initializeKeyboardState =
            PlatformPolicy.shouldInitializeKeyboardState(
                restarting = restarting,
                stateInitialized = keyboardStateInitialized,
                sameEditor = editorIdentity == activeEditorIdentity,
            )
        if (!restarting || editorIdentity != activeEditorIdentity) inputQueue.invalidate()
        if (initializeKeyboardState) {
            pinyin = preferences.getBoolean("default_pinyin", true)
            nineKeyPinyin = preferences.getBoolean("pinyin_nine_key", false)
            keyboardPage = PlatformPolicy.initialKeyboardPage(attribute?.inputType ?: InputType.TYPE_CLASS_TEXT)
            chineseSymbols = pinyin
            shiftState = ShiftState.LOWER
            lastCommittedDigit = false
            oneHandMode = OneHandMode.fromStored(preferences.getString("one_hand_mode", null))
            keyboardSize = KeyboardSize.fromStored(preferences.getString("keyboard_size", null))
            highContrast = preferences.getBoolean("high_contrast", false)
            symbolPage = 0
            candidatePanelExpanded = false
            keyboardStateInitialized = true
        }
        activeEditorIdentity = editorIdentity
        feedback.prepare()
        pendingSpeech = null
        pendingSpeechEditor = null
        val personalizedLearningAllowed =
            ((attribute?.imeOptions ?: 0) and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) == 0
        learningAllowed = preferences.getBoolean("learning_enabled", true) && personalizedLearningAllowed
        val allowLearning = learningAllowed
        val allowNetwork = preferences.getBoolean("online_system_speech", false)
        val application = attribute?.packageName ?: ""
        val variation = (attribute?.inputType ?: 0) and InputType.TYPE_MASK_VARIATION
        passwordScope = PlatformPolicy.isPassword(attribute?.inputType ?: InputType.TYPE_CLASS_TEXT)
        emojiRecentSnapshot = null
        offlineDictation.cancel()
        acceptingSpeechResults = false
        speechRecognizer?.cancel()
        voiceState = VoiceState.IDLE
        val scope = when {
            passwordScope -> 1
            variation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS -> 2
            variation == InputType.TYPE_TEXT_VARIATION_URI -> 3
            else -> 0
        }
        val engine = selectedEngine()
        val shuangpinScheme = preferences.getInt("shuangpin_scheme", 0)
        val fuzzyFlags = preferences.getInt("fuzzy_pinyin_flags", 0)
        inputQueue.dispatch {
            NativeIme.setPrivacy(handle, allowLearning, allowNetwork)
            NativeIme.setApplicationId(handle, application)
            NativeIme.setScope(handle, scope)
            NativeIme.setPinyinOptions(handle, shuangpinScheme, fuzzyFlags)
            NativeIme.switchEngine(handle, engine)
            if (initializeKeyboardState) NativeIme.command(handle, 3)
        }
        if (initializeKeyboardState) {
            hasComposition = false
            localPreedit = ""
        }
    }

    override fun onFinishInput() {
        inputQueue.invalidate()
        pendingSpeech = null
        pendingSpeechEditor = null
        offlineDictation.cancel()
        handwritingPanel?.dispose()
        stopDeleteRepeat()
        acceptingSpeechResults = false
        speechRecognizer?.cancel()
        voiceState = VoiceState.IDLE
        inputQueue.dispatch { if (handle != 0L) NativeIme.command(handle, 3) }
        hasComposition = false
        localPreedit = ""
        super.onFinishInput()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        pendingSpeech = null
        pendingSpeechEditor = null
        offlineDictation.cancel()
        handwritingPanel?.dispose()
        stopDeleteRepeat()
        acceptingSpeechResults = false
        speechRecognizer?.cancel()
        voiceState = VoiceState.IDLE
        super.onFinishInputView(finishingInput)
    }

    private fun currentViewStyleSignature(): String =
        "$keyboardTextSize|$highContrast|${darkMode()}|${resources.configuration.orientation}|${resources.configuration.fontScale}"

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        feedback.prepare()
        // Rebuild surfaces only when theme, text size, contrast, or layout metrics
        // actually changed, avoiding unnecessary view-tree churn on every focus switch.
        if (::keyboardRows.isInitialized && viewStyleSignature != currentViewStyleSignature()) {
            setInputView(onCreateInputView())
        }
        if (::candidates.isInitialized) {
            candidates.removeAllViews()
            if (hasComposition && lastCandidates.length() > 0) showCandidatePage(lastCandidates, 0)
            updateCandidateHeader()
        }
        if (::keyboardRows.isInitialized) renderKeyboard()
    }

    private fun stableNavigationBottom(insets: WindowInsets): Int = if (Build.VERSION.SDK_INT >= 30) {
        // Visibility can briefly be false while the IME navigation buttons are
        // being installed or reconfigured. Keep their stable safe area reserved.
        insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars() or WindowInsets.Type.captionBar()).bottom
    } else {
        @Suppress("DEPRECATION")
        insets.stableInsetBottom
    }

    private fun currentNavigationBottom(dispatched: WindowInsets? = null): Int {
        val root = window?.window?.decorView?.rootWindowInsets ?: dispatched
        // Root insets can be absent/empty before the first attach. Window
        // metrics supplies the display safe area before measuring the keyboard.
        val metrics = if (Build.VERSION.SDK_INT >= 30) runCatching {
            window?.window?.windowManager?.currentWindowMetrics?.windowInsets?.let(::stableNavigationBottom)
        }.getOrNull() else null
        return if (root == null && metrics == null) navigationInsetBottom
            else maxOf(root?.let(::stableNavigationBottom) ?: 0, metrics ?: 0)
    }

    override fun onCreateInputView(): View {
        viewStyleSignature = currentViewStyleSignature()
        val basePadding = dp(4)
        // Include known navigation insets in the FIRST measurement. Applying
        // them only during inset dispatch can shrink the already measured body.
        navigationInsetBottom = currentNavigationBottom()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(keyboardBackground())
            setPadding(basePadding, basePadding, basePadding, basePadding + navigationInsetBottom)
            setOnApplyWindowInsetsListener { view, insets ->
                val navigationBottom = currentNavigationBottom(insets)
                navigationInsetBottom = navigationBottom
                if (view.paddingBottom != basePadding + navigationBottom) {
                    view.setPadding(basePadding, basePadding, basePadding, basePadding + navigationBottom)
                    // Request another full traversal outside inset dispatch;
                    // do not rebuild the keyboard or discard current handwriting.
                    view.post {
                        if (view.isAttachedToWindow) {
                            view.requestLayout()
                            window?.window?.decorView?.requestLayout()
                        }
                    }
                }
                insets
            }
        }
        modeIndicator = TextView(this).apply {
            // Normal keyboard modes need no title row or reserved blank space.
            visibility = View.GONE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(modeText())
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, dp(6), 0)
        }
        candidates = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
            setOnHierarchyChangeListener(object : android.view.ViewGroup.OnHierarchyChangeListener {
                override fun onChildViewAdded(parent: View?, child: View?) { updateTopRow() }
                override fun onChildViewRemoved(parent: View?, child: View?) { updateTopRow() }
            })
        }
        candidateExpandKey = key("⌄", 1f, 18f, "展开全部候选") { toggleCandidatePanel() }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(48), LinearLayout.LayoutParams.MATCH_PARENT)
        }
        root.addView(modeIndicator, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(26)))
        topRow = FrameLayout(this)
        toolbar = null
        candidateStrip = LinearLayout(this).apply {
            contentDescription = "顶栏候选"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(candidateBackground())
            addView(HorizontalScrollView(this@ZhimoInputMethodService).apply {
                isHorizontalScrollBarEnabled = false
                isFillViewport = true
                addView(
                    candidates,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.MATCH_PARENT,
                    ),
                )
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
            addView(candidateExpandKey)
            addView(key("工具", 1f, 12f, "键盘工具") { showKeyboardTools() },
                LinearLayout.LayoutParams(dp(44), LinearLayout.LayoutParams.MATCH_PARENT))
        }
        topRow.addView(candidateStrip, FrameLayout.LayoutParams(-1, -1))
        root.addView(topRow, LinearLayout.LayoutParams(-1, dp(candidateHeightDp())))

        keyboardRows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; contentDescription = "键盘按键区域" }
        root.addView(keyboardRows)
        renderKeyboard()
        updateCandidateHeader()
        root.requestApplyInsets()
        return root
    }

    private var pinyin = false

    private fun toggleEngine(initialShift: ShiftState = ShiftState.LOWER) {
        if (keyboardPage == KeyboardPage.HANDWRITING && handwritingPanel?.canLeave() == false) return
        val previous = pinyin
        if (!resetCompositionForModeChange()) return
        pinyin = !pinyin
        if (NativeIme.switchEngine(handle, selectedEngine()) != 0) {
            pinyin = previous
        } else {
            hasComposition = false
            shiftState = if (pinyin) ShiftState.LOWER else initialShift
            lastCommittedDigit = false
        }
        renderKeyboard()
        renderActions()
    }

    private fun showKeyboardPage(page: KeyboardPage) {
        if (page == KeyboardPage.HANDWRITING && passwordScope) {
            showImeMessage("密码输入不启用手写识别")
            return
        }
        if (keyboardPage == page) return
        if (keyboardPage == KeyboardPage.HANDWRITING && handwritingPanel?.canLeave() == false) return
        if (!resetCompositionForModeChange()) return
        if (page == KeyboardPage.EMOJI) {
            emojiReturnPage = if (keyboardPage == KeyboardPage.HANDWRITING) KeyboardPage.HANDWRITING else KeyboardPage.TEXT
            emojiRecentSnapshot = null
        }
        keyboardPage = page
        if (page == KeyboardPage.HANDWRITING) {
            acceptingSpeechResults = false
            speechRecognizer?.cancel()
            voiceState = VoiceState.IDLE
        }
        if (page == KeyboardPage.SYMBOL) chineseSymbols = pinyin
        if (page == KeyboardPage.SYMBOL) symbolPage = 0
        candidatePanelExpanded = false
        renderKeyboard()
        renderActions()
    }

    private fun selectedEngine(): String =
        PlatformPolicy.engine(pinyin, nativeRimeAvailable && learningAllowed && !passwordScope, nineKeyPinyin,
            getSharedPreferences("zhimo", MODE_PRIVATE).getBoolean("unified_pinyin_learning", true))

    private fun togglePinyinLayout() {
        if (keyboardPage == KeyboardPage.HANDWRITING && handwritingPanel?.canLeave() == false) return
        if (!pinyin) return
        if (!resetCompositionForModeChange()) return
        val previous = nineKeyPinyin
        nineKeyPinyin = !nineKeyPinyin
        if (NativeIme.switchEngine(handle, selectedEngine()) != 0) {
            nineKeyPinyin = previous
        } else {
            getSharedPreferences("zhimo", MODE_PRIVATE)
                .edit()
                .putBoolean("pinyin_nine_key", nineKeyPinyin)
                .apply()
        }
        renderKeyboard()
        renderActions()
    }

    private fun resetCompositionForModeChange(): Boolean {
        if (pendingSpeech != null) {
            showImeMessage("请先确认或取消语音结果")
            return false
        }
        if (offlineDictation.active) {
            offlineDictation.cancel()
            acceptingSpeechResults = false
            voiceState = VoiceState.IDLE
        }
        // Mode changes and literals finish the current word, never discard it.
        if (hasComposition) {
            // Nine-key digits are internal codes; never commit raw digits when no candidate exists.
            if (pinyin && nineKeyPinyin && lastCandidates.length() == 0) {
                showImeMessage("请先调整拼音或清空后再切换")
                return false
            }
            if (NativeIme.command(handle, 2) != 0) {
                showImeMessage("当前输入未能提交，请重试或选词")
                return false
            }
            renderActions()
            scheduleLearningSave()
            if (hasComposition) {
                showImeMessage("已确认前面的字，请继续选择剩余拼音或清空后切换")
                return false
            }
        }
        currentInputConnection.finishComposingText()
        if (handle != 0L) NativeIme.command(handle, 3)
        hasComposition = false
        localPreedit = ""
        candidatePanelExpanded = false
        lastCandidates = JSONArray()
        return true
    }

    private fun renderKeyboard() {
        t9ContentSignature = null
        stopDeleteRepeat()
        handwritingPanel?.dispose()
        handwritingPanel = null
        keyboardRows.removeAllViews()
        spaceKey = null
        toolbar?.let { topRow.removeView(it) }
        toolbar = textToolbar().also { topRow.addView(it, FrameLayout.LayoutParams(-1, -1)) }
        updateTopRow()
        applyKeyboardWidth()
        if (pendingSpeech != null) {
            renderSpeechReview()
            return
        }
        if (candidatePanelExpanded && lastCandidates.length() > 0) {
            renderExpandedCandidates()
            return
        }
        when (keyboardPage) {
            KeyboardPage.NUMBER -> renderNumberKeyboard()
            KeyboardPage.SYMBOL -> renderSymbolKeyboard()
            KeyboardPage.EMOJI -> renderEmojiKeyboard()
            KeyboardPage.TEXT -> renderTextKeyboard()
            KeyboardPage.HANDWRITING -> {
                if (!passwordScope) {
                    handwritingPanel = HandwritingPanel(this, if (highContrast) Color.WHITE else keyText(), keyboardBackground(), keyboardTextSize.scale, candidates, commit = { text ->
                        if (keyboardPage != KeyboardPage.HANDWRITING || passwordScope) false
                        else currentInputConnection?.commitText(text, 1) == true
                    }, onLiteral = { value -> commitLiteral(value) }, onDelete = { deletePreviousEditorGrapheme() }, feedback = feedback)
                    keyboardRows.addView(handwritingPanel)
                }
            }
        }
        keyboardRows.addView(functionRow())
    }

    private fun applyKeyboardWidth() {
        val fraction = KeyboardUiModel.keyboardWidthFraction(
            oneHandMode,
            resources.configuration.smallestScreenWidthDp,
        )
        keyboardRows.layoutParams = LinearLayout.LayoutParams(
            if (fraction == 1f) LinearLayout.LayoutParams.MATCH_PARENT else
                (((keyboardRows.parent as? View)?.width?.takeIf { it > 0 }
                    ?: resources.configuration.screenWidthDp.let { dp(it) }) - dp(8))
                    .times(fraction).toInt(),
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            gravity = when (oneHandMode) {
                OneHandMode.LEFT -> Gravity.START
                OneHandMode.RIGHT -> Gravity.END
                OneHandMode.CENTER -> Gravity.CENTER_HORIZONTAL
            }
        }
    }

    private fun renderTextKeyboard() {
        segmentationKey = null
        t9Sidebar = null
        if (pinyin && nineKeyPinyin) {
            keyboardRows.addView(t9Board())
        } else {
            val transform: (Char) -> String = { character ->
                if (!pinyin && uppercase) character.uppercase() else character.toString()
            }
            keyboardRows.addView(keyRow("qwertyuiop", transform = transform))
            keyboardRows.addView(keyRow("asdfghjkl", sideWeight = 0.5f, transform = transform))
            keyboardRows.addView(keyRow("zxcvbnm", sideWeight = 1.5f, transform = transform))
        }
    }

    private fun t9Board() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        val height = dp(keyHeightDp()) * 3
        fun column(weight: Float) = LinearLayout(this@ZhimoInputMethodService).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, height, weight)
        }
        t9Sidebar = column(0.85f)
        addView(t9Sidebar)
        refreshT9Sidebar()
        addView(column(3f).apply {
            addView(t9KeyRow(listOf("1\n'" to "'", "2\nABC" to "2", "3\nDEF" to "3")))
            addView(t9KeyRow(listOf("4\nGHI" to "4", "5\nJKL" to "5", "6\nMNO" to "6")))
            addView(t9KeyRow(listOf("7\nPQRS" to "7", "8\nTUV" to "8", "9\nWXYZ" to "9")))
        })
        addView(column(0.8f).apply {
            val buttons = listOf(repeatingDeleteKey(1f, 24f, "⌫"),
                key("清空", labelSizeSp = 19f, description = "清空当前拼音") {
                    // Clear only the active composition; never erase committed editor text.
                    if (hasComposition) { command(3); currentInputConnection.finishComposingText() }
                }, key(enterKeyLabel(), labelSizeSp = 19f) { pressEnter() })
            buttons.forEach { button ->
                button.layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
                addView(button)
            }
        })
        layoutParams = LinearLayout.LayoutParams(-1, height)
    }

    private fun refreshT9Sidebar() {
        val sidebar = t9Sidebar ?: return
        val signature = "$hasComposition|$selectedPinyinReading|${pinyinReadings.joinToString(",")}|${isLandscape()}"
        if (t9ContentSignature == signature) return
        t9ContentSignature = signature
        sidebar.removeAllViews()
        if (hasComposition && pinyinReadings.isNotEmpty()) {
            val options = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            (listOf("" to "自动") + pinyinReadings.map { it to it }).forEach { (reading, label) ->
                options.addView(key(label, labelSizeSp = 18f, description = if (reading.isEmpty()) "自动选择拼音" else "选择拼音：$reading",
                    role = KeyboardKeyRole.TAB) {
                    if (signature == t9ContentSignature) engineEdit({ NativeIme.select(handle, "pinyin-reading:$reading") })
                }.apply {
                    isSelected = if (reading.isEmpty()) selectedPinyinReading == null else selectedPinyinReading == reading
                    layoutParams = LinearLayout.LayoutParams(-1, dp((48 * keyboardTextSize.scale).toInt()))
                })
            }
            sidebar.addView(android.widget.ScrollView(this).apply {
                contentDescription = "九键可选拼音"
                addView(options)
            }, LinearLayout.LayoutParams(-1, -1))
        } else {
            (if (isLandscape()) listOf("，", "。", "？") else listOf("，", "。", "？", "！")).forEach { value ->
                sidebar.addView(key(value, labelSizeSp = 24f, preview = true, role = KeyboardKeyRole.CHARACTER) { commitLiteral(value) }.apply {
                    layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
                })
            }
        }
    }

    private fun insertPinyinBoundary() {
        if (pinyin && hasComposition && !localPreedit.trimEnd().endsWith("'")) feed("'")
    }

    private fun shiftKeyLabel(): String = when (shiftState) {
        ShiftState.LOWER -> "⇧"
        ShiftState.ONCE -> "⇧"
        ShiftState.LOCKED -> "⇧ 大写"
    }

    private fun refreshSegmentationKey() {
        segmentationKey?.apply {
            val label = if (pinyin && hasComposition) "分词" else if (!pinyin) shiftKeyLabel() else "⇧"
            if (text.toString() != label) text = label
            isSelected = !pinyin && shiftState.isUppercase
            contentDescription = when {
                pinyin && hasComposition -> "拼音手动分词"
                pinyin -> "切换到英文大写"
                shiftState == ShiftState.LOCKED -> "大写锁定，点击恢复小写"
                shiftState == ShiftState.ONCE -> "单次大写，再点锁定大写"
                else -> "切换单次大写"
            }
        }
    }

    private fun textToolbar(): View {
        val row = LinearLayout(this).apply {
        contentDescription = "顶栏工具"
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        if (!pinyin) {
            addView(key(shiftKeyLabel(), 0.9f, 12f) {
                if (keyboardPage == KeyboardPage.HANDWRITING && handwritingPanel?.canLeave() == false) return@key
                shiftState = shiftState.onTap()
                renderKeyboard()
            }.apply { isSelected = shiftState.isUppercase })
        } else {
            addView(key(if (nineKeyPinyin) "26键" else "9键", 0.9f, 12f) {
                if (keyboardPage != KeyboardPage.TEXT) showKeyboardPage(KeyboardPage.TEXT)
                if (keyboardPage == KeyboardPage.TEXT) togglePinyinLayout()
            })
        }
        addView(key("123", 0.8f, 12f) { showKeyboardPage(KeyboardPage.NUMBER) })
        addView(key("#+=", 0.8f, 12f, "符号键盘") { showKeyboardPage(KeyboardPage.SYMBOL) })
        addView(key("手写", 0.9f, 15f, "手写输入") { showKeyboardPage(KeyboardPage.HANDWRITING) })
        val languageTarget = if (pinyin) "切英" else "切中"
        val languageDescription = if (pinyin) "切换到英文输入" else "切换到中文拼音"
        addView(key(languageTarget, 0.9f, 14f, languageDescription) { toggleEngine() })
        addView(key("😊", 0.9f, 18f, "表情键盘") { showKeyboardPage(KeyboardPage.EMOJI) }.apply {
            setOnLongClickListener { showKeyboardTools(this); true }
        })
        if (!passwordScope) {
            addView(key("粘贴", 0.85f, 13f, "粘贴剪贴板文字") { commitClipboard() })
        }
        addView(key(oneHandLabel(), 0.8f, 14f, "切换单手键盘位置") {
            if (keyboardPage != KeyboardPage.HANDWRITING || handwritingPanel?.canLeave() != false) cycleOneHandMode()
        })
        val width = maxOf(dp(48), (dp(resources.configuration.screenWidthDp) - dp(8)) / childCount - dp(4))
        for (index in 0 until childCount) {
            (getChildAt(index).layoutParams as LinearLayout.LayoutParams).apply { this.width = width; weight = 0f }
            getChildAt(index).isSelected = when (index) {
                1 -> keyboardPage == KeyboardPage.NUMBER
                2 -> keyboardPage == KeyboardPage.SYMBOL
                3 -> keyboardPage == KeyboardPage.HANDWRITING
                5 -> keyboardPage == KeyboardPage.EMOJI
                else -> false
            }
        }
        }
        return HorizontalScrollView(this).apply {
            contentDescription = "顶栏工具"
            isHorizontalScrollBarEnabled = false
            addView(row, android.widget.FrameLayout.LayoutParams(-2, -1))
        }
    }

    /** The candidate strip and idle tools share one fixed-height row. */
    private fun updateTopRow() {
        if (!::candidateStrip.isInitialized || !::topRow.isInitialized) return
        val hasChoices = candidates.childCount > 0
        candidateStrip.setBackgroundColor(if (keyboardPage == KeyboardPage.HANDWRITING) keyboardBackground() else candidateBackground())
        candidateStrip.visibility = if (hasChoices) View.VISIBLE else View.GONE
        toolbar?.visibility = if (hasChoices) View.GONE else View.VISIBLE
    }

    private fun showKeyboardTools(anchor: View = candidateStrip.getChildAt(candidateStrip.childCount - 1)) {
        val popup = android.widget.PopupMenu(this, anchor)
        listOf("123", "符号", "手写", if (nineKeyPinyin) "26键" else "9键", "切换中英", "表情", "切换单手键盘位置", "个人词库", "撤销上次学习", "粘贴剪贴板").forEachIndexed { index, label ->
            popup.menu.add(0, index, if (index >= 7) index - 7 else index + 3, label)
        }
        popup.menu.findItem(3).isEnabled = pinyin
        popup.menu.findItem(9).isEnabled = !passwordScope
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                0 -> showKeyboardPage(KeyboardPage.NUMBER)
                1 -> showKeyboardPage(KeyboardPage.SYMBOL)
                2 -> showKeyboardPage(KeyboardPage.HANDWRITING)
                3 -> {
                    if (keyboardPage == KeyboardPage.HANDWRITING && handwritingPanel?.canLeave() == false) return@setOnMenuItemClickListener true
                    if (pinyin) {
                        showKeyboardPage(KeyboardPage.TEXT)
                        if (keyboardPage == KeyboardPage.TEXT) togglePinyinLayout()
                    }
                }
                4 -> toggleEngine()
                5 -> showKeyboardPage(KeyboardPage.EMOJI)
                6 -> if (keyboardPage != KeyboardPage.HANDWRITING || handwritingPanel?.canLeave() != false) cycleOneHandMode()
                7 -> showPersonalWords(anchor)
                8 -> changePersonalWord("", 2)
                9 -> commitClipboard()
            }
            true
        }
        popup.show()
    }

    private fun renderNumberKeyboard() {
        KeyboardUiModel.numberRows(currentInputEditorInfo?.inputType ?: InputType.TYPE_CLASS_TEXT)
            .forEach { keyboardRows.addView(literalKeyRow(it, KeyboardTypography.NUMBER)) }
    }

    private fun renderSymbolKeyboard() {
        val pages = if (chineseSymbols) KeyboardUiModel.chineseSymbolPages else KeyboardUiModel.englishSymbolPages
        val rows = pages[symbolPage.coerceIn(pages.indices)]
        rows.forEach { keyboardRows.addView(literalKeyRow(it)) }
    }

    private fun renderEmojiKeyboard() {
        val preferences = getSharedPreferences("zhimo", MODE_PRIVATE)
        val canRemember = learningAllowed && !passwordScope
        val tabs = LinearLayout(this).apply {
            (EmojiCatalog.categories.keys + "最近").forEach { category ->
                addView(key(category, labelSizeSp = 15f, description = "表情分类：$category", role = KeyboardKeyRole.TAB) {
                    emojiCategory = category; emojiRecentSnapshot = null; renderKeyboard()
                }.apply {
                    isSelected = emojiCategory == category
                    layoutParams = LinearLayout.LayoutParams(dp((58 * keyboardTextSize.scale).toInt()), -1)
                })
            }
        }
        val tabHeight = dp(48)
        keyboardRows.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(tabs, FrameLayout.LayoutParams(-2, -1))
        }, LinearLayout.LayoutParams(-1, tabHeight))
        val values = if (emojiCategory == "最近") {
            if (canRemember) emojiRecentSnapshot ?: EmojiCatalog.recent(preferences.getString("emoji_recent", "").orEmpty()).also { emojiRecentSnapshot = it }
            else emptyList()
        } else EmojiCatalog.categories.getValue(emojiCategory)
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (emojiCategory == "最近" && canRemember && values.isNotEmpty()) {
            content.addView(key("清除记录…", labelSizeSp = 14f, description = "清空最近表情") {}.apply {
                layoutParams = LinearLayout.LayoutParams(-1, dp(48))
                setOnClickListener {
                    android.widget.PopupMenu(this@ZhimoInputMethodService, this).apply {
                        menu.add("确认清空最近表情")
                        setOnMenuItemClickListener {
                            preferences.edit().remove("emoji_recent").apply()
                            emojiRecentSnapshot = null; renderKeyboard(); true
                        }
                        show()
                    }
                }
            })
        }
        if (values.isEmpty()) content.addView(TextView(this).apply {
            text = if (canRemember) "暂无最近表情，点选表情后显示在这里" else "当前输入不读取或记录最近表情"
            textSize = 14f; gravity = Gravity.CENTER; setTextColor(keyText())
            layoutParams = keyboardRowParams()
        })
        val width = (resources.configuration.screenWidthDp - 8) * KeyboardUiModel.keyboardWidthFraction(oneHandMode, resources.configuration.smallestScreenWidthDp)
        val columns = KeyboardVisualStyle.emojiColumns(width, keyboardTextSize.scale * resources.configuration.fontScale)
        values.chunked(columns).forEach { entries ->
            content.addView(LinearLayout(this).apply {
                repeat(columns) { column ->
                    val value = entries.getOrNull(column)
                    addView(key(value.orEmpty(), labelSizeSp = 28f, description = value?.let { "输入表情：$it" } ?: "空位", role = KeyboardKeyRole.EMOJI) {
                        // Do not rebuild or reorder the visible grid while tapping repeatedly.
                        if (value != null && commitLiteral(value, refreshKeyboard = false) && canRemember) {
                            preferences.edit().putString("emoji_recent", EmojiCatalog.remember(preferences.getString("emoji_recent", "").orEmpty(), value)).apply()
                        }
                    }.apply { isEnabled = value != null; if (value == null) visibility = View.INVISIBLE })
                }
                layoutParams = keyboardRowParams()
            })
        }
        keyboardRows.addView(android.widget.ScrollView(this).apply { addView(content) },
            LinearLayout.LayoutParams(-1, dp(keyHeightDp()) * 3 - tabHeight))
    }

    private fun t9KeyRow(keys: List<Pair<String, String>>) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        keys.forEach { (label, value) ->
            val parts = label.split('\n', limit = 2)
            val digitShortcut = if (value == "'") "1" else value
            addView(key(if (value == "'") "分词" else parts.last(), labelSizeSp = KeyboardTypography.T9, description = label,
                longPressValue = digitShortcut,
                secondaryLabel = parts.first(), role = KeyboardKeyRole.CHARACTER) { if (value == "'") insertPinyinBoundary() else feed(value) })
        }
        layoutParams = keyboardRowParams()
    }

    private fun literalKeyRow(values: List<String>, labelSizeSp: Float = KeyboardTypography.SYMBOL) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        values.forEach { value ->
            addView(key(value, labelSizeSp = labelSizeSp, preview = true, role = KeyboardKeyRole.CHARACTER) { commitLiteral(value) })
        }
        layoutParams = keyboardRowParams()
    }

    private fun functionRow() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        when (keyboardPage) {
            KeyboardPage.TEXT -> addTextFunctionKeys()
            KeyboardPage.HANDWRITING -> {
                addView(key("符号", 1f, 19f, "符号键盘") { showKeyboardPage(KeyboardPage.SYMBOL) })
                addView(key(if (pinyin) "拼音" else "英文", 1f, 19f) { showKeyboardPage(KeyboardPage.TEXT) })
                addView(dictationSpaceKey(2f, 20f) { handwritingPanel?.confirmFirstOr { pressSpace() } })
                addView(key("123", 1f, 21f) { showKeyboardPage(KeyboardPage.NUMBER) })
                if (isLandscape()) addView(repeatingDeleteKey(1f, 22f))
                addView(key(enterKeyLabel(), 1f, 19f) { handwritingPanel?.confirmFirstOr { pressEnter() } })
            }
            KeyboardPage.NUMBER -> {
                addView(key(KeyboardVisualStyle.textReturnLabel(pinyin), 1f, 15f) { showKeyboardPage(KeyboardPage.TEXT) })
                addView(key("#+=", 1f, 13f, "符号键盘") { showKeyboardPage(KeyboardPage.SYMBOL) })
                addView(dictationSpaceKey(2.2f, 14f) { pressSpace() })
                addView(repeatingDeleteKey(1.1f, 13f))
                addView(key(enterKeyLabel(), 1.1f, 15f, role = KeyboardKeyRole.PRIMARY) { pressEnter() })
            }
            KeyboardPage.SYMBOL -> {
                addView(key(KeyboardVisualStyle.textReturnLabel(pinyin), 0.9f, 15f) { showKeyboardPage(KeyboardPage.TEXT) })
                addView(dictationSpaceKey(1.4f, 15f) { pressSpace() })
                addView(key("😊", 0.75f, 18f, "表情键盘") { showKeyboardPage(KeyboardPage.EMOJI) })
                addView(key("第${symbolPage + 1}页", 0.9f, 12f, "切换符号页") {
                    symbolPage = (symbolPage + 1) % 2
                    renderKeyboard()
                    updateCandidateHeader()
                })
                addView(key(if (chineseSymbols) "英符" else "中符", 0.9f, 13f) {
                    chineseSymbols = !chineseSymbols
                    symbolPage = 0
                    renderKeyboard()
                    updateCandidateHeader()
                })
                addView(repeatingDeleteKey(0.8f, 13f))
                addView(key(enterKeyLabel(), 0.9f, 15f, role = KeyboardKeyRole.PRIMARY) { pressEnter() })
            }
            KeyboardPage.EMOJI -> {
                addView(key(if (emojiReturnPage == KeyboardPage.HANDWRITING) "手写" else KeyboardVisualStyle.textReturnLabel(pinyin), 1f, 15f, "返回表情前的输入模式") { showKeyboardPage(emojiReturnPage) })
                addView(dictationSpaceKey(2f, 15f) { pressSpace() })
                addView(repeatingDeleteKey(0.9f, 13f))
                addView(key(enterKeyLabel(), 1.2f, 15f, role = KeyboardKeyRole.PRIMARY) { pressEnter() })
            }
        }
        layoutParams = keyboardRowParams()
    }

    private fun LinearLayout.addTextFunctionKeys() {
        if (pinyin && nineKeyPinyin) {
            addView(key("符号", 1f, 19f, "符号键盘") { showKeyboardPage(KeyboardPage.SYMBOL) })
            addView(key("中/英", 1f, 18f, "切换到英文输入") { toggleEngine() })
            addView(dictationSpaceKey(1.7f, 20f) { pressSpace() })
            addView(key("123", 1f, 21f) { showKeyboardPage(KeyboardPage.NUMBER) })
            return
        }
        addView(key(if (pinyin) "，" else ",", 0.75f, KeyboardTypography.SYMBOL) { commitLiteral(if (pinyin) "，" else ",") })
        addView(dictationSpaceKey(2.4f, 20f) { pressSpace() })
        addView(key(if (pinyin) "。" else ".", 0.75f, KeyboardTypography.SYMBOL) { commitLiteral(if (pinyin) "。" else ".") })
        addView(key(enterKeyLabel(), 1f, 18f) { pressEnter() })
    }

    private fun enterKeyLabel(): String = when (currentInputEditorInfo?.imeOptions?.and(EditorInfo.IME_MASK_ACTION)) {
        EditorInfo.IME_ACTION_SEARCH -> "搜索"
        EditorInfo.IME_ACTION_SEND -> "发送"
        EditorInfo.IME_ACTION_DONE -> "完成"
        EditorInfo.IME_ACTION_NEXT -> "下一项"
        EditorInfo.IME_ACTION_GO -> "前往"
        else -> "回车"
    }

    private fun spaceKeyLabel(): String = when (voiceState) {
        VoiceState.LISTENING -> "松开结束"
        VoiceState.PROCESSING -> if (speechPreparing) "准备中" else "识别中"
        else -> if (keyboardPage == KeyboardPage.TEXT && pinyin && hasComposition) "选词" else "空格"
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun dictationSpaceKey(weight: Float, size: Float, onTap: () -> Unit): Button {
        val gesture = HoldToTalkGesture()
        return key(spaceKeyLabel(), weight, size, secondaryLabel = "按住说话", role = KeyboardKeyRole.CHARACTER) {
            if (voiceState == VoiceState.LISTENING || voiceState == VoiceState.PROCESSING) toggleDictation()
            else onTap()
        }.apply {
            spaceKey = this
            tooltipText = "短按空格或选词；按住说话，松开结束并直接上屏；滑出取消"
            setOnLongClickListener {
                val token = gesture.longPress()
                inputQueue.dispatch {
                    if (token != null && !gesture.begin(token)) return@dispatch
                    if (hasComposition || handwritingPanel?.canLeave() == false) {
                    showImeMessage("请先完成当前拼音或手写，再开始语音")
                } else {
                    this@ZhimoInputMethodService.feedback.emit(this, KeyFeedback.LONG_PRESS)
                    toggleDictation()
                } }
                true
            }
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> gesture.down()
                    MotionEvent.ACTION_UP -> {
                        if (gesture.release()) finishHeldDictation()
                        if (gesture.suppressTap) {
                            view.isPressed = false
                            view.cancelLongPress()
                            return@setOnTouchListener true
                        }
                    }
                    MotionEvent.ACTION_CANCEL -> if (gesture.cancel()) cancelHeldDictation()
                    MotionEvent.ACTION_POINTER_DOWN -> {
                        if (gesture.cancel()) cancelHeldDictation()
                        view.cancelLongPress()
                        view.isPressed = false
                    }
                }
                false
            }
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) = Unit
                override fun onViewDetachedFromWindow(view: View) {
                    if (gesture.cancel()) cancelHeldDictation()
                }
            })
            updateSpaceKeyUi()
        }
    }

    private fun cancelHeldDictation() {
        offlineDictation.cancel()
        speechRecognizer?.cancel()
        acceptingSpeechResults = false
        speechPreparing = false
        speechPartial = ""
        voiceState = VoiceState.IDLE
        updateVoiceUi()
    }

    private fun finishHeldDictation() {
        if (!acceptingSpeechResults) return
        if (speechPreparing) {
            cancelHeldDictation() // Never open the microphone after the finger was released.
            return
        }
        offlineDictation.finish()
        voiceState = VoiceState.PROCESSING
        updateVoiceUi()
    }

    private fun updateSpaceKeyUi() {
        spaceKey?.apply {
            val label = spaceKeyLabel()
            if (text.toString() != label) text = label
            contentDescription = if (voiceState == VoiceState.LISTENING || voiceState == VoiceState.PROCESSING) voiceKeyDescription() else spaceKeyLabel()
            (this as? KeyboardKeyView)?.apply {
                secondaryLabel = when (voiceState) {
                    VoiceState.LISTENING -> "滑出取消"
                    VoiceState.PROCESSING -> if (speechPreparing) "请保持按住" else "轻点取消"
                    else -> "按住说话"
                }
                drawIcon = false
            }
        }
    }

    private fun keyRow(
        keys: String,
        sideWeight: Float = 0f,
        transform: (Char) -> String = { it.toString() },
    ) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        val bottom = keys == "zxcvbnm"
        if (bottom) addView(key(if (!pinyin) shiftKeyLabel() else "⇧", sideWeight, 20f,
            if (pinyin) "切换到英文大写" else "切换字母大小写") {
            if (pinyin && hasComposition) insertPinyinBoundary()
            else if (pinyin) toggleEngine(initialShift = ShiftState.ONCE)
            else { shiftState = shiftState.onTap(); renderKeyboard() }
        }.also { segmentationKey = it; refreshSegmentationKey() }) else if (sideWeight > 0f) addView(keySpacer(sideWeight))
        keys.forEach { character ->
            val value = transform(character)
            addView(key(
                if (!pinyin && !uppercase) value.lowercase() else value.uppercase(), description = value,
                longPressValue = KeyboardUiModel.longPressValue(character, chinese = pinyin),
                preview = true,
                role = KeyboardKeyRole.CHARACTER,
            ) { feed(value) })
        }
        if (bottom) addView(repeatingDeleteKey(sideWeight, 23f, "⌫"))
        else if (sideWeight > 0f) addView(keySpacer(sideWeight))
        layoutParams = keyboardRowParams()
    }

    private fun keyboardRowParams() =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(keyHeightDp()))

    private fun keyHeightDp(): Int =
        if (isLandscape()) 54 else KeyboardUiModel.keyHeightDp(
            resources.configuration.orientation,
            keyboardSize,
            resources.configuration.fontScale,
        ).coerceAtLeast(maxOf((60 * keyboardTextSize.scale).toInt(), if (pinyin && nineKeyPinyin) 64 else 60))

    private fun candidateHeightDp(): Int =
        (54 * keyboardTextSize.scale * resources.configuration.fontScale.coerceIn(1f, 1.35f)).toInt()

    private fun keySpacer(weight: Float) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun key(
        label: String,
        weight: Float = 1f,
        labelSizeSp: Float = KeyboardTypography.LETTER,
        description: String = label,
        longPressValue: String? = null,
        preview: Boolean = false,
        secondaryLabel: String? = null,
        role: KeyboardKeyRole = KeyboardKeyRole.FUNCTION,
        action: (() -> Unit)? = null,
    ) = KeyboardKeyView(this).apply {
        feedback = { this@ZhimoInputMethodService.feedback.emit(this) }
        text = label
        contentDescription = description
        isAllCaps = false
        gravity = Gravity.CENTER
        includeFontPadding = false
        val visualRole = role
        typeface = android.graphics.Typeface.create(if (highContrast || visualRole == KeyboardKeyRole.PRIMARY) "sans-serif-medium" else "sans-serif", android.graphics.Typeface.NORMAL)
        selectionIndicator = visualRole == KeyboardKeyRole.TAB
        minWidth = 0
        minHeight = 0
        minimumWidth = 0
        minimumHeight = 0
        this.secondaryLabel = secondaryLabel ?: longPressValue
        hintSizeSp = KeyboardTypography.HINT * keyboardTextSize.scale
        hintColor = if (highContrast) keyText() else if (darkMode()) 0xFFBDC2CC.toInt() else 0xFF59616E.toInt()
        setPadding(0, if (this.secondaryLabel != null) dp(12) else 0, 0, 0)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, labelSizeSp.coerceAtLeast(KeyboardTypography.FUNCTION) * keyboardTextSize.scale)
        maxLines = 1
        val maximumSp = (labelSizeSp.coerceAtLeast(KeyboardTypography.FUNCTION) * keyboardTextSize.scale).toInt()
        val minimumSp = minOf(if (label.length == 1) 18 else 14, maximumSp)
        if (maximumSp > minimumSp) setAutoSizeTextTypeUniformWithConfiguration(
            minimumSp, maximumSp, 1, TypedValue.COMPLEX_UNIT_SP,
        )
        drawIcon = label in setOf("⌫", "删除", "🎙", "停止", "识别", "重试", "↔", "左手", "右手", "⇧", "⇧ 大写", "⌃", "⌄", "‹", "›")
            || (label == "😊" && description == "表情键盘")
        setTextColor(keyText())
        backgroundTintList = null
        fun surface(color: Int) = GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(5).toFloat()
            // A quiet edge separates solid keys without heavy shadows or changing hit areas.
            if (!highContrast && color != Color.TRANSPARENT) {
                setStroke(dp(1).coerceAtLeast(1), if (darkMode()) 0xFF555B65.toInt() else 0xFFD0D4DC.toInt())
            }
        }
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), surface(keyPressed()))
            addState(intArrayOf(android.R.attr.state_selected), surface(keyPressed()))
            val color = when {
                highContrast -> keyBackground()
                visualRole == KeyboardKeyRole.EMOJI || visualRole == KeyboardKeyRole.TAB -> Color.TRANSPARENT
                visualRole == KeyboardKeyRole.PRIMARY -> keyPressed()
                visualRole == KeyboardKeyRole.FUNCTION && label != "空格" && label != "选词" -> if (darkMode()) 0xFF454B55.toInt() else 0xFFD2D7E0.toInt()
                else -> keyBackground()
            }
            addState(intArrayOf(), surface(color))
        }
        // Expand the visible key face while retaining a small gap and the full-cell hit area.
        background = android.graphics.drawable.InsetDrawable(background, dp(1), dp(2), dp(1), dp(2))
        stateListAnimator = null
        setOnClickListener {
            inputQueue.dispatch { action?.invoke() ?: feed(label) }
        }
        if (longPressValue != null) {
            setOnLongClickListener {
                this@ZhimoInputMethodService.feedback.emit(this, KeyFeedback.LONG_PRESS)
                inputQueue.dispatch { commitLiteral(longPressValue) }
                true
            }
        }
        if (preview) {
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> showKeyPreview(view, label)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dismissKeyPreview()
                }
                false
            }
        }
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight).apply {
            setMargins(0, 0, 0, 0)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun repeatingDeleteKey(
        weight: Float,
        labelSizeSp: Float,
        label: String = "删除",
    ): Button {
        var repeated = false
        var cancelled = false
        var repeatView: View? = null
        val repeat = object : Runnable {
            override fun run() {
                if (cancelled) return
                repeated = true
                inputQueue.dispatch { pressBackspace() }
                repeatView?.let { feedback.emit(it, KeyFeedback.REPEAT) }
                if (deleteRepeat === this && !cancelled) uiHandler.postDelayed(this, 65L)
            }
        }
        return key(label, weight, labelSizeSp, "删除，长按连续删除") {
            if (!repeated && !cancelled) pressBackspace()
            repeated = false
        }.apply {
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        stopDeleteRepeat()
                        deleteRepeat = repeat
                        repeated = false
                        cancelled = false
                        repeatView = view
                        showKeyPreview(view, label)
                        uiHandler.postDelayed(repeat, 380L)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        uiHandler.removeCallbacks(repeat)
                        if (event.actionMasked == MotionEvent.ACTION_CANCEL) cancelled = true
                        dismissKeyPreview()
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (event.x < 0 || event.y < 0 || event.x >= view.width || event.y >= view.height) {
                            cancelled = true
                            view.isPressed = false
                            uiHandler.removeCallbacks(repeat)
                            view.cancelLongPress()
                            dismissKeyPreview()
                        }
                    }
                }
                false
            }
        }
    }

    private fun showKeyPreview(anchor: View, label: String) {
        if (passwordScope) return
        if (label.length > 3 || label.contains('\n')) return
        val popup = keyPreview ?: PopupWindow(
            TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                setTextColor(keyText())
                background = ColorDrawable(keyBackground())
                elevation = dp(6).toFloat()
            },
            maxOf(anchor.width, dp(52)),
            dp(58),
            false,
        ).apply {
            isClippingEnabled = false
            elevation = dp(8).toFloat()
        }.also { keyPreview = it }
        (popup.contentView as TextView).apply {
            text = label
            setTextColor(keyText())
            setBackgroundColor(keyBackground())
        }
        val targetWidth = maxOf(anchor.width, dp(52))
        if (popup.isShowing) popup.update(anchor, (anchor.width - targetWidth) / 2,
            -anchor.height - dp(58) - dp(4), targetWidth, dp(58))
        else {
            popup.width = targetWidth
            popup.showAsDropDown(anchor, (anchor.width - targetWidth) / 2, -anchor.height - dp(58) - dp(4))
        }
    }

    private fun dismissKeyPreview() {
        keyPreview?.dismiss()
    }

    private fun feed(text: String) {
        lastCommittedDigit = false
        val dropOneShotShift = !pinyin && shiftState == ShiftState.ONCE
        engineEdit({ NativeIme.feed(handle, text) }) {
            if (dropOneShotShift && shiftState == ShiftState.ONCE) {
                shiftState = ShiftState.LOWER
                renderKeyboard()
            }
        }
    }

    private fun commitLiteral(text: String, refreshKeyboard: Boolean = true): Boolean {
        if (hasComposition && !resetCompositionForModeChange()) return false
        val connection = currentInputConnection ?: return false
        // Smart half-width decimal point / colon directly after a digit (e.g. 3.14, 12:30).
        val effective = when {
            lastCommittedDigit && text == "。" -> "."
            lastCommittedDigit && text == "：" -> ":"
            else -> text
        }
        val committed = if (KeyboardUiModel.isPairedSymbol(effective) && effective.length == 2) {
            connection.beginBatchEdit()
            val ok = connection.commitText(effective.substring(0, 1), 1) &&
                connection.commitText(effective.substring(1, 2), 0)
            connection.endBatchEdit()
            ok
        } else {
            connection.commitText(effective, 1)
        }
        if (!committed) return false
        lastCommittedDigit = effective.length == 1 && effective[0] in '0'..'9'
        candidates.removeAllViews()
        updateCandidateHeader()
        if (refreshKeyboard) renderKeyboard()
        return true
    }

    private fun stopDeleteRepeat() {
        deleteRepeat?.let { uiHandler.removeCallbacks(it) }
        deleteRepeat = null
        dismissKeyPreview()
    }

    private fun pressSpace() {
        if (!PlatformPolicy.shouldRouteEditingToEngine(keyboardPage)) {
            currentInputConnection?.commitText(" ", 1)
            return
        }
        val wasComposing = hasComposition
        if (!wasComposing) {
            currentInputConnection?.commitText(" ", 1)
            return
        }
        if (pinyin && nineKeyPinyin) {
            pressEnter()
            return
        }
        command(2) {
            scheduleLearningSave()
            if (PlatformPolicy.shouldInsertLiteralSpace(pinyin, wasComposing)) {
                currentInputConnection?.commitText(" ", 1)
            }
        }
    }

    private fun pressBackspace() {
        if (keyboardPage == KeyboardPage.HANDWRITING) { handwritingPanel?.backspace(); return }
        if (!PlatformPolicy.shouldRouteEditingToEngine(keyboardPage)) {
            deletePreviousEditorGrapheme()
            return
        }
        val wasComposing = hasComposition
        if (!wasComposing) {
            deletePreviousEditorGrapheme()
            return
        }
        command(0)
    }

    private fun deletePreviousEditorGrapheme() {
        val connection = currentInputConnection ?: return
        if (passwordScope) {
            connection.deleteSurroundingTextInCodePoints(1, 0)
            return
        }
        val before = connection.getTextBeforeCursor(64, 0)?.toString().orEmpty()
        val utf16Length = PlatformText.previousGraphemeUtf16Length(before)
        if (utf16Length > 0) connection.deleteSurroundingText(utf16Length, 0)
    }

    private fun pressEnter() {
        if (!PlatformPolicy.shouldRouteEditingToEngine(keyboardPage)) {
            if (!sendDefaultEditorAction(false)) currentInputConnection?.commitText("\n", 1)
            return
        }
        val wasComposing = hasComposition
        if (!wasComposing) {
            if (!sendDefaultEditorAction(false)) currentInputConnection?.commitText("\n", 1)
            return
        }
        // Nine-key digits are an internal spelling code, not text to submit.
        if (pinyin && nineKeyPinyin) {
            val candidate = lastCandidates.optJSONObject(0)
            if (candidate != null) selectCandidate(candidate.getString("id"))
            else android.widget.Toast.makeText(this, "请调整拼音或选择左侧读音", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        command(1) {
            scheduleLearningSave()
        }
    }

    private fun command(value: Int, after: () -> Unit = {}) {
        engineEdit({ NativeIme.command(handle, value) }, after)
    }

    private fun engineEdit(edit: () -> Int, after: () -> Unit = {}) {
        inputQueue.compute({
            android.os.Trace.beginSection("Zhimo.engine.edit")
            try {
                check(edit() == 0) { "输入引擎处理失败" }
                Pair(InputActionDecoder.decode(NativeIme.actions(handle)), NativeIme.learningNotice(handle))
            } finally { android.os.Trace.endSection() }
        }) { result ->
            result.onSuccess { (actions, notice) ->
                applyActions(actions); after()
                if (notice.isNotEmpty() && learningAllowed && !passwordScope) showImeMessage("已记住新词：$notice")
            }.onFailure {
                showImeMessage("输入处理失败，请重试")
            }
        }
    }

    private fun renderActions() {
        if (inputQueue.working) { inputQueue.dispatch { renderActions() }; return }
        val actions = runCatching { InputActionDecoder.decode(NativeIme.actions(handle)) }.getOrElse {
            NativeIme.command(handle, 3)
            hasComposition = false
            localPreedit = ""
            lastCandidates = JSONArray()
            pinyinReadings = emptyList()
            selectedPinyinReading = null
            candidatePanelExpanded = false
            candidates.removeAllViews()
            currentInputConnection?.finishComposingText()
            updateCandidateHeader()
            refreshSegmentationKey()
            updateSpaceKeyUi()
            return
        }
        applyActions(actions)
    }

    private fun applyActions(actions: List<InputAction>) {
        if (!::candidates.isInitialized) return
        android.os.Trace.beginSection("Zhimo.candidates.apply")
        try { applyDecodedActions(actions) } finally { android.os.Trace.endSection() }
    }

    private fun applyDecodedActions(actions: List<InputAction>) {
        val wasExpanded = candidatePanelExpanded
        var receivedCandidates = false
        for (action in actions) {
            when (action) {
                InputAction.Close -> {
                    nativeCandidatePage = 0
                    nativeHasNextPage = false
                    hasComposition = false
                    localPreedit = ""
                    currentInputConnection.finishComposingText()
                }
                is InputAction.Commit -> {
                    hasComposition = false
                    localPreedit = ""
                    currentInputConnection.commitText(action.text, 1)
                }
                is InputAction.Composition -> {
                    hasComposition = action.text.isNotEmpty()
                    localPreedit = if (pinyin) action.text else ""
                    if (!pinyin) currentInputConnection.setComposingText(action.text, 1)
                }
                is InputAction.Candidates -> {
                    receivedCandidates = true
                    showCandidates(action.values)
                }
                is InputAction.Page -> {
                    nativeCandidatePage = action.index
                    nativeHasNextPage = action.hasNext
                }
                is InputAction.Readings -> {
                    pinyinReadings = action.values
                    selectedPinyinReading = action.selected
                }
            }
        }
        if (!receivedCandidates && !hasComposition) {
            candidateRevision++
            candidates.removeAllViews()
            lastCandidates = JSONArray()
            candidatePanelExpanded = false
        }
        updateCandidateHeader()
        if (!hasComposition) { pinyinReadings = emptyList(); selectedPinyinReading = null }
        refreshSegmentationKey()
        if (pinyin && nineKeyPinyin && keyboardPage == KeyboardPage.TEXT) refreshT9Sidebar()
        updateSpaceKeyUi()
        if (candidatePanelExpanded || wasExpanded) renderKeyboard()
    }

    private fun showCandidates(values: JSONArray) {
        candidateRevision++
        lastCandidates = values
        showCandidatePage(values, 0)
    }

    private fun showCandidatePage(values: JSONArray, page: Int) {
        val pageSize = CANDIDATE_STRIP_SIZE
        val safePage = page.coerceIn(0, ((values.length() - 1).coerceAtLeast(0)) / pageSize)
        val start = safePage * pageSize
        val end = minOf(values.length(), start + pageSize)
        for (index in start until end) {
            val position = index - start
            val value = values.getJSONObject(index)
            val existing = candidates.getChildAt(position) as? TextView
            if (existing == null) candidates.addView(candidateView(value, index == start))
            else bindCandidate(existing, value, index == start)
        }
        while (candidates.childCount > end - start) candidates.removeViewAt(candidates.childCount - 1)
        candidatePanelPage = safePage
    }

    private fun candidateView(value: org.json.JSONObject, highlighted: Boolean) = TextView(this).apply {
        isSoundEffectsEnabled = false
        isHapticFeedbackEnabled = false
        bindCandidate(this, value, highlighted)
        setOnLongClickListener {
            if (!inputQueue.pending) showWordActions(this, (tag as org.json.JSONObject).optString("commit_text"))
            true
        }
        setOnClickListener {
            // The visible row can belong to the previous keystroke while decoding runs.
            if (!inputQueue.pending) {
                feedback.emit(this)
                val id = (tag as org.json.JSONObject).getString("id")
                inputQueue.dispatch { selectCandidate(id) }
            }
        }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.MATCH_PARENT,
        )
    }

    private fun bindCandidate(view: TextView, value: org.json.JSONObject, highlighted: Boolean) = with(view) {
        tag = value
        val display = value.getString("display_text")
        val annotation = if (value.isNull("annotation")) "" else value.optString("annotation", "")
        text = candidateLabel(display, annotation, highlighted)
        contentDescription = getString(R.string.candidate_description, display)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, KeyboardTypography.CANDIDATE * keyboardTextSize.scale)
        setTextColor(candidateText())
        gravity = Gravity.CENTER
        setPadding(dp(14), 0, dp(14), 0)
        if (highlighted) {
            setBackgroundColor(keyPressed())
            if (highContrast) setTextColor(Color.BLACK)
        } else setBackgroundColor(Color.TRANSPARENT)
    }

    private var learningSaveWarningShown = false

    private fun personalLearningAvailable(): Boolean {
        val available = handle != 0L && learningAllowed && !passwordScope && selectedEngine() == "pinyin.reference"
        if (!available) showImeMessage("请在开启学习的统一拼音模式中管理词库")
        return available
    }

    private fun showWordActions(anchor: View, word: String) {
        if (word.isEmpty() || !personalLearningAvailable()) return
        android.widget.PopupMenu(this, anchor).apply {
            menu.add(0, 0, 0, "降低学习优先级：$word")
            menu.add(0, 1, 1, "删除学习记录：$word")
            menu.add(0, 2, 2, "撤销上次学习（不删除文字）")
            setOnMenuItemClickListener { item -> changePersonalWord(word, item.itemId); true }
            show()
        }
    }

    private fun changePersonalWord(word: String, operation: Int) {
        if (inputQueue.pending || !personalLearningAvailable()) return
        inputQueue.dispatch {
            if (!personalLearningAvailable()) return@dispatch
            val refresh = hasComposition
            inputQueue.compute({
                val code = NativeIme.manageWord(handle, word, operation)
                val actions = if (code == 0 && refresh && NativeIme.feed(handle, "") == 0)
                    InputActionDecoder.decode(NativeIme.actions(handle)) else emptyList()
                Pair(code, actions)
            }) { result ->
                val code = result.getOrNull()?.first ?: -1
                result.getOrNull()?.second?.takeIf { it.isNotEmpty() }?.let { applyActions(it) }
                showImeMessage(when {
                    code < 0 -> "学习修改或保存失败，请检查存储空间"
                    code == 1 -> if (operation == 2) "没有可撤销的学习记录" else "暂无该词可修改的学习记录"
                    operation == 2 -> "已撤销上次学习，输入框文字未改变"
                    operation == 1 -> "已删除学习记录；系统词仍可能出现"
                    else -> "已降低学习优先级；系统词频不变"
                })
            }
        }
    }

    private fun showPersonalWords(anchor: View) {
        if (inputQueue.pending || !personalLearningAvailable()) return
        inputQueue.dispatch {
            inputQueue.compute({ org.json.JSONObject(NativeIme.personalWords(handle)).getJSONArray("words") }) { result ->
                result.onSuccess { words ->
                    if (!personalLearningAvailable() || !anchor.isAttachedToWindow) return@onSuccess
                    if (words.length() == 0) { showImeMessage("暂无学习词；完成连拼选词后会自动记录"); return@onSuccess }
                    fun page(start: Int) {
                        android.widget.PopupMenu(this, anchor).apply {
                            for (index in start until minOf(start + 30, words.length())) {
                                val word = words.getJSONObject(index)
                                menu.add(0, index, index - start, "${word.getString("text")} · ${word.getString("reading")} · 学习分 ${word.getLong("count")}")
                            }
                            if (start > 0) menu.add(0, -1, 31, "上一页")
                            if (start + 30 < words.length()) menu.add(0, -2, 32, "下一页")
                            setOnMenuItemClickListener { item ->
                                when (item.itemId) {
                                    -1 -> page(start - 30)
                                    -2 -> page(start + 30)
                                    else -> showWordActions(anchor, words.getJSONObject(item.itemId).getString("text"))
                                }; true
                            }
                            show()
                        }
                    }
                    page(0)
                }.onFailure { showImeMessage("读取个人词库失败") }
            }
        }
    }

    private fun scheduleLearningSave() {
        val previousFailure = NativeIme.learningStatus(handle) < 0
        val submitted = NativeIme.scheduleFlush(handle)
        if ((previousFailure || submitted < 0) && !learningSaveWarningShown) {
            learningSaveWarningShown = true
            android.widget.Toast.makeText(this, "个人词频暂未保存，请检查存储空间；输入仍可继续", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun selectCandidate(id: String) {
        engineEdit({ NativeIme.select(handle, id) }) {
            scheduleLearningSave()
            if (candidatePanelExpanded) { candidatePanelExpanded = false; renderKeyboard() }
        }
    }

    private fun toggleCandidatePanel() {
        if (lastCandidates.length() <= CANDIDATE_STRIP_SIZE && !nativeHasNextPage && nativeCandidatePage == 0) return
        candidatePanelExpanded = !candidatePanelExpanded
        candidatePanelPage = 0
        candidateExpandKey.text = if (candidatePanelExpanded) "⌃" else "⌄"
        candidateExpandKey.contentDescription = if (candidatePanelExpanded) "收起候选" else "展开全部候选"
        renderKeyboard()
    }

    private fun renderExpandedCandidates() {
        val nativePaging = selectedEngine() in setOf("rime", "pinyin.reference")
        val availableDp = (keyboardRows.width.takeIf { it > 0 }
            ?: resources.configuration.screenWidthDp.let { dp(it) }) / resources.displayMetrics.density
        val columns = KeyboardTypography.expandedColumns(availableDp, keyboardTextSize)
        val pageSize = columns * 4
        val maxPage = ((lastCandidates.length() - 1).coerceAtLeast(0)) / pageSize
        candidatePanelPage = candidatePanelPage.coerceIn(0, maxPage)
        val start = candidatePanelPage * pageSize
        val end = minOf(lastCandidates.length(), start + pageSize)
        val rowCount = ((end - start + columns - 1) / columns).coerceAtLeast(1)
        repeat(rowCount) { rowIndex ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                layoutParams = keyboardRowParams()
            }
            repeat(columns) { column ->
                val index = start + rowIndex * columns + column
                if (index < end) {
                    val revision = candidateRevision
                    val candidate = lastCandidates.getJSONObject(index)
                    val display = candidate.getString("display_text")
                    val annotation = if (candidate.isNull("annotation")) "" else candidate.optString("annotation", "")
                    row.addView(key(
                        display,
                        labelSizeSp = KeyboardTypography.CANDIDATE,
                        description = getString(R.string.candidate_description, display),
                    ) { if (revision == candidateRevision) selectCandidate(candidate.getString("id")) }.apply {
                        maxLines = 2
                        text = candidateLabel(display, annotation, false, onKey = true)
                        setOnLongClickListener {
                            if (revision == candidateRevision && !inputQueue.pending) showWordActions(this, candidate.optString("commit_text"))
                            true
                        }
                    })
                } else {
                    row.addView(keySpacer(1f))
                }
            }
            keyboardRows.addView(row)
        }
        keyboardRows.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(key("‹", 1f, 22f, "上一页候选") {
                if (candidatePanelPage > 0) {
                    candidatePanelPage--
                    renderKeyboard()
                } else if (nativePaging && nativeCandidatePage > 0) {
                    command(6)
                }
            })
            addView(key("返回键盘", 2f, 14f) { toggleCandidatePanel() })
            addView(key(if (nativePaging) "${nativeCandidatePage + 1} · ${candidatePanelPage + 1}/${maxPage + 1}" else "${candidatePanelPage + 1}/${maxPage + 1}", 1f, 13f, "候选页码") {})
            addView(key("›", 1f, 22f, "下一页候选") {
                if (candidatePanelPage < maxPage) {
                    candidatePanelPage++
                    renderKeyboard()
                } else if (nativePaging && nativeHasNextPage) {
                    command(7)
                }
            })
            layoutParams = keyboardRowParams()
        })
    }

    private fun updateCandidateHeader() {
        if (!::modeIndicator.isInitialized) return
        val voiceStatus = when (voiceState) {
            VoiceState.LISTENING -> if (speechPartial.isNotEmpty()) "临时：" + speechPartial.takeLast(100)
                else getString(R.string.voice_listening) + speechMeter
            VoiceState.PROCESSING -> if (speechPreparing) "准备语音模型…" else getString(R.string.voice_processing)
            VoiceState.ERROR -> getString(R.string.voice_unavailable)
            VoiceState.IDLE -> null
        }
        // Reserve no space while idle. Never guess a T9 reading from candidate ranking.
        val reading = if (pinyin && hasComposition && localPreedit.isNotEmpty()) {
            if (nineKeyPinyin) {
                NineKeyPresentation.reading(localPreedit, pinyinReadings, selectedPinyinReading)
            } else localPreedit
        } else ""
        modeIndicator.text = voiceStatus ?: reading
        modeIndicator.visibility = if (modeIndicator.text.isEmpty()) View.GONE else View.VISIBLE
        modeIndicator.contentDescription = if (voiceStatus != null) voiceStatus else "待选拼音：$reading"
        candidateExpandKey.visibility = if (lastCandidates.length() > CANDIDATE_STRIP_SIZE || nativeHasNextPage || nativeCandidatePage > 0) View.VISIBLE else View.GONE
        candidateExpandKey.text = if (candidatePanelExpanded) "⌃" else "⌄"
    }

    private fun candidateLabel(display: String, annotation: String, highlighted: Boolean, onKey: Boolean = false): CharSequence {
        if (annotation.isBlank()) return display
        return SpannableString("$display\n$annotation").apply {
            val start = display.length + 1
            setSpan(RelativeSizeSpan(KeyboardTypography.ANNOTATION / KeyboardTypography.CANDIDATE), start, length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            val color = if (highContrast && (highlighted || onKey)) Color.BLACK else if (highContrast) candidateText() else modeText()
            setSpan(ForegroundColorSpan(color), start, length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics,
        ).toInt()

    private fun darkMode(): Boolean =
        resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    private fun keyboardBackground(): Int = when {
        highContrast -> Color.BLACK
        darkMode() -> 0xFF202124.toInt()
        else -> 0xFFE3E5EB.toInt()
    }
    private fun candidateBackground(): Int = when {
        highContrast -> Color.BLACK
        darkMode() -> 0xFF292A2D.toInt()
        else -> 0xFFE3E5EB.toInt()
    }
    private fun keyBackground(): Int = when {
        highContrast -> Color.WHITE
        darkMode() -> 0xFF383E47.toInt()
        else -> 0xFFFAFAFC.toInt()
    }
    private fun keyPressed(): Int = when {
        highContrast -> Color.YELLOW
        darkMode() -> 0xFF465C80.toInt()
        else -> 0xFFC5D5F0.toInt()
    }
    private fun keyText(): Int = when {
        highContrast -> Color.BLACK
        darkMode() -> 0xFFE5E8EE.toInt()
        else -> 0xFF363D48.toInt()
    }
    private fun candidateText(): Int = when {
        highContrast -> Color.WHITE
        darkMode() -> 0xFFE5E8EE.toInt()
        else -> 0xFF363D48.toInt()
    }
    private fun modeText(): Int = when {
        highContrast -> Color.YELLOW
        darkMode() -> 0xFFAFC6FF.toInt()
        else -> 0xFF3454D1.toInt()
    }

    private fun oneHandLabel(): String = when (oneHandMode) {
        OneHandMode.CENTER -> "↔"
        OneHandMode.LEFT -> "左手"
        OneHandMode.RIGHT -> "右手"
    }

    private fun cycleOneHandMode() {
        oneHandMode = oneHandMode.next()
        getSharedPreferences("zhimo", MODE_PRIVATE)
            .edit()
            .putString("one_hand_mode", oneHandMode.storedValue)
            .apply()
        renderKeyboard()
        updateCandidateHeader()
    }

    private fun commitClipboard() {
        if (passwordScope) {
            showImeMessage("密码输入框禁止读取剪贴板")
            return
        }
        val clipboard = getSystemService(ClipboardManager::class.java)
        val item = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)
        val text = item?.coerceToText(this)?.toString().orEmpty()
        if (text.isBlank()) {
            showImeMessage("剪贴板为空")
            return
        }
        commitLiteral(text)
    }

    private fun voiceKeyDescription(): String = when (voiceState) {
        VoiceState.IDLE, VoiceState.ERROR -> "开始语音输入"
        VoiceState.LISTENING -> "停止语音输入"
        VoiceState.PROCESSING -> "取消语音识别"
    }

    private fun updateVoiceUi() {
        updateSpaceKeyUi()
        updateCandidateHeader()
    }

    private fun toggleDictation() {
        if (offlineDictation.active) {
            if (voiceState == VoiceState.LISTENING) {
                offlineDictation.finish()
                voiceState = VoiceState.PROCESSING
            } else {
                offlineDictation.cancel()
                acceptingSpeechResults = false
                voiceState = VoiceState.IDLE
            }
            updateVoiceUi()
            return
        }
        if (acceptingSpeechResults) {
            if (voiceState == VoiceState.LISTENING) {
                speechRecognizer?.stopListening()
                voiceState = VoiceState.PROCESSING
                updateVoiceUi()
                return
            }
            acceptingSpeechResults = false
            speechRecognizer?.cancel()
            voiceState = VoiceState.IDLE
            updateVoiceUi()
        } else {
            startOfflineDictation()
        }
    }

    override fun onUpdateSelection(oldSelStart: Int, oldSelEnd: Int, newSelStart: Int,
        newSelEnd: Int, candidatesStart: Int, candidatesEnd: Int) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        if (pendingSpeech != null && (oldSelStart != newSelStart || oldSelEnd != newSelEnd)) {
            pendingSpeech = null
            pendingSpeechEditor = null
            if (::keyboardRows.isInitialized) renderKeyboard()
        }
        if (offlineDictation.active && (oldSelStart != newSelStart || oldSelEnd != newSelEnd)) {
            offlineDictation.cancel()
            acceptingSpeechResults = false
            voiceState = VoiceState.IDLE
            updateVoiceUi()
        }
    }

    private fun startOfflineDictation() {
        if (passwordScope) { showImeMessage("密码输入框禁止语音输入"); return }
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            showImeMessage("请先在知墨设置中授予麦克风权限"); return
        }
        if (hasComposition || handwritingPanel?.canLeave() == false) {
            showImeMessage("请先完成当前拼音或手写，再开始语音"); return
        }
        val editor = activeEditorIdentity
        val language = if (pinyin) "zh" else "en"
        val preferences = getSharedPreferences("zhimo", MODE_PRIVATE)
        acceptingSpeechResults = true
        speechPreparing = true
        speechMeter = ""
        speechPartial = ""
        voiceState = VoiceState.PROCESSING
        updateVoiceUi()
        try {
            offlineDictation.start({ listening ->
                speechPreparing = false
                voiceState = if (listening) VoiceState.LISTENING else VoiceState.PROCESSING
                updateVoiceUi()
            }, { text, error ->
                if (acceptingSpeechResults && !passwordScope && editor == activeEditorIdentity && handle != 0L) {
                    if (!text.isNullOrBlank()) {
                        val normalized = SpeechText.normalize(text, language, preferences.getBoolean("speech_simplified", true))
                        inputQueue.dispatch {
                            if (editor == activeEditorIdentity && !passwordScope && handle != 0L) engineEdit({
                                NativeIme.speechResult(handle, normalized, language, Float.NaN, true)
                            })
                        }
                    } else showImeMessage(error ?: "未识别到语音，请靠近麦克风重试")
                }
                acceptingSpeechResults = false
                voiceState = VoiceState.IDLE
                updateVoiceUi()
            }, partial = { text ->
                if (acceptingSpeechResults && !passwordScope && editor == activeEditorIdentity && handle != 0L) {
                    speechPartial = text
                    updateCandidateHeader()
                }
            }, progress = { seconds, level ->
                    speechMeter = " ${seconds}s / 60s · " + if (level < .003f) "音量偏低" else "收到声音"
                    updateCandidateHeader()
                })
            updateVoiceUi()
            showImeMessage("按住空格，显示“松开结束”后说话；松开直接上屏，滑出取消，最长 60 秒")
        } catch (_: LinkageError) {
            acceptingSpeechResults = false
            voiceState = VoiceState.ERROR
            updateVoiceUi()
            showImeMessage("内置语音引擎不可用，请重新安装完整包")
        }
    }

    private fun showImeMessage(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun renderSpeechReview() {
        val preview = TextView(this).apply {
            text = pendingSpeech
            contentDescription = "语音转录待确认"
            setTextColor(candidateText())
            textSize = 23f * keyboardTextSize.scale
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        keyboardRows.addView(android.widget.ScrollView(this).apply { addView(preview) },
            LinearLayout.LayoutParams(-1, dp(keyHeightDp() * 3)))
        keyboardRows.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = keyboardRowParams()
            addView(key("取消", 1f, 18f, "取消语音结果") {
                pendingSpeech = null; pendingSpeechEditor = null; renderKeyboard()
            })
            addView(key("重录", 1f, 18f, "重新录音") {
                pendingSpeech = null; pendingSpeechEditor = null; renderKeyboard(); startOfflineDictation()
            })
            addView(key("删尾", 1f, 18f, "删除转录末字") {
                val value = pendingSpeech.orEmpty()
                if (value.isNotEmpty()) pendingSpeech = value.dropLast(PlatformText.previousGraphemeUtf16Length(value))
                preview.text = pendingSpeech
            })
            addView(key("确认", 1f, 18f, "确认语音上屏") {
                val value = pendingSpeech
                if (!passwordScope && pendingSpeechEditor == activeEditorIdentity && !value.isNullOrBlank()) {
                    if (currentInputConnection?.commitText(value, 1) != true) {
                        showImeMessage("上屏失败，请重试"); return@key
                    }
                }
                pendingSpeech = null; pendingSpeechEditor = null; renderKeyboard()
            })
        })
    }

    private fun startSystemDictation() {
        speechPreparing = false
        speechMeter = ""
        val allowNetwork = getSharedPreferences("zhimo", MODE_PRIVATE)
            .getBoolean("online_system_speech", false)
        val onDeviceAvailable = Build.VERSION.SDK_INT >= 31 &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
        if (passwordScope) {
            showImeMessage("密码输入框禁止语音输入")
            return
        }
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            showImeMessage("请先在知墨输入法（Zhimo）设置中授予麦克风权限")
            return
        }
        if (!onDeviceAvailable && !allowNetwork) {
            showImeMessage("没有端侧语音识别器；可在设置中允许系统语音服务联网")
            return
        }
        if (!PlatformPolicy.mayStartSpeech(
                passwordScope,
                checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
                onDeviceAvailable,
                allowNetwork,
            )
        ) return
        val recognizer = runCatching { obtainSpeechRecognizer(allowNetwork) }.getOrNull() ?: run {
            voiceState = VoiceState.ERROR
            updateVoiceUi()
            showImeMessage("语音识别器不可用")
            return
        }
        if (speechRecognizer !== recognizer) {
            speechRecognizer = recognizer
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (speechRecognizer !== recognizer || !acceptingSpeechResults) return
                    voiceState = VoiceState.LISTENING
                    updateVoiceUi()
                }
                override fun onBeginningOfSpeech() {
                    if (speechRecognizer !== recognizer || !acceptingSpeechResults) return
                    voiceState = VoiceState.LISTENING
                    updateVoiceUi()
                }
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() {
                    if (speechRecognizer !== recognizer || !acceptingSpeechResults) return
                    voiceState = VoiceState.PROCESSING
                    updateVoiceUi()
                }
                override fun onError(error: Int) {
                    if (speechRecognizer !== recognizer || !acceptingSpeechResults) return
                    acceptingSpeechResults = false
                    voiceState = VoiceState.ERROR
                    updateVoiceUi()
                    showImeMessage("语音识别失败（$error）")
                    uiHandler.postDelayed({
                        if (speechRecognizer === recognizer && voiceState == VoiceState.ERROR) {
                            voiceState = VoiceState.IDLE
                            updateVoiceUi()
                        }
                    }, 1800L)
                }
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
                override fun onPartialResults(results: Bundle?) {
                    if (speechRecognizer === recognizer) deliverSpeech(results, false)
                }
                override fun onResults(results: Bundle?) {
                    if (speechRecognizer === recognizer) deliverSpeech(results, true)
                }
            })
        }
        val request = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            systemSpeechLanguage = if (pinyin) "zh-CN" else "en-US"
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, systemSpeechLanguage)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        }
        try {
            acceptingSpeechResults = true
            voiceState = VoiceState.LISTENING
            updateVoiceUi()
            recognizer.startListening(request)
        } catch (_: SecurityException) {
            acceptingSpeechResults = false
            voiceState = VoiceState.ERROR
            updateVoiceUi()
            showImeMessage("麦克风权限不可用")
        } catch (_: IllegalStateException) {
            acceptingSpeechResults = false
            voiceState = VoiceState.ERROR
            updateVoiceUi()
            showImeMessage("语音识别器正忙")
        }
    }

    private fun obtainSpeechRecognizer(allowNetwork: Boolean): SpeechRecognizer? {
        val useOnDevice = Build.VERSION.SDK_INT >= 31 &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
        if (!useOnDevice && !allowNetwork) return null
        // A fresh recognizer gives every request a distinct callback identity.
        acceptingSpeechResults = false
        speechRecognizer?.destroy()
        recognizerIsOnDevice = useOnDevice
        return if (useOnDevice) {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
        } else {
            SpeechRecognizer.createSpeechRecognizer(this)
        }
    }

    private fun deliverSpeech(results: Bundle?, finalResult: Boolean) {
        if (!acceptingSpeechResults || passwordScope) return
        val values = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return
        val text = values.firstOrNull() ?: return
        val confidence = results.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)?.firstOrNull() ?: Float.NaN
        val language = systemSpeechLanguage
        inputQueue.dispatch { engineEdit({ NativeIme.speechResult(handle, text, language, confidence, finalResult) }) }
        if (finalResult) {
            acceptingSpeechResults = false
            voiceState = VoiceState.IDLE
            updateVoiceUi()
        } else {
            voiceState = VoiceState.LISTENING
            updateVoiceUi()
        }
    }

    private companion object {
        const val CANDIDATE_STRIP_SIZE = 5
    }
}
