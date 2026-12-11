package com.example.data.ads

import android.app.Activity
import android.content.Context
import android.util.Log
import com.example.data.model.DEFAULT_TEST_REWARDED_AD_UNIT_ID
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.rewarded.RewardedAd
import com.google.android.gms.ads.rewarded.RewardedAdLoadCallback
import com.google.android.gms.ads.rewarded.ServerSideVerificationOptions
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface RewardedAdLoadState {
    data object Idle : RewardedAdLoadState
    data object Loading : RewardedAdLoadState
    data class Ready(val adUnitId: String, val isTestUnit: Boolean) : RewardedAdLoadState
    data class Unavailable(val reason: String) : RewardedAdLoadState
}

sealed interface AdConfigTestState {
    data object Idle : AdConfigTestState
    data class Testing(val adUnitId: String, val isTestMode: Boolean) : AdConfigTestState
    data class Success(
        val adUnitId: String,
        val isTestMode: Boolean,
        val adapterSummary: String,
        val responseId: String
    ) : AdConfigTestState
    data class Failed(
        val adUnitId: String,
        val isTestMode: Boolean,
        val errorCode: Int,
        val message: String
    ) : AdConfigTestState
}

/**
 * Genuine Google AdMob Rewarded Ads SDK integration.
 * Lazily initializes MobileAds on a background thread when ads or admin diagnostics are used,
 * so app cold start is never slowed down or polluted by eager WebView initialization.
 * Never grants fake rewards — callbacks fire strictly from Google AdMob's
 * OnUserEarnedRewardListener upon genuine ad completion.
 */
class RewardedAdManager {
    private val sdkInitialized = AtomicBoolean(false)
    private val sdkInitializing = AtomicBoolean(false)
    private val initLock = Any()
    private val pendingReadyCallbacks = mutableListOf<() -> Unit>()
    private val pendingErrorCallbacks = mutableListOf<(String) -> Unit>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var rewardedAd: RewardedAd? = null
    private var loadedUnitId: String? = null
    private var loadingUnitId: String? = null

    private val _state = MutableStateFlow<RewardedAdLoadState>(RewardedAdLoadState.Idle)
    val state: StateFlow<RewardedAdLoadState> = _state.asStateFlow()

    private val _configTestState = MutableStateFlow<AdConfigTestState>(AdConfigTestState.Idle)
    val configTestState: StateFlow<AdConfigTestState> = _configTestState.asStateFlow()

    fun initializeSdk(
        context: Context,
        onError: ((String) -> Unit)? = null,
        onReady: (() -> Unit)? = null
    ) {
        if (sdkInitialized.get()) {
            onReady?.invoke()
            return
        }
        synchronized(initLock) {
            if (sdkInitialized.get()) {
                onReady?.invoke()
                return
            }
            if (onReady != null) pendingReadyCallbacks.add(onReady)
            if (onError != null) pendingErrorCallbacks.add(onError)
            if (!sdkInitializing.compareAndSet(false, true)) {
                return
            }
        }
        val appContext = context.applicationContext
        scope.launch {
            try {
                MobileAds.initialize(appContext) {
                    val callbacks: List<() -> Unit>
                    synchronized(initLock) {
                        sdkInitialized.set(true)
                        sdkInitializing.set(false)
                        callbacks = pendingReadyCallbacks.toList()
                        pendingReadyCallbacks.clear()
                        pendingErrorCallbacks.clear()
                    }
                    Log.d(TAG, "Google Mobile Ads SDK initialized")
                    if (callbacks.isNotEmpty()) {
                        scope.launch(Dispatchers.Main) {
                            callbacks.forEach { it() }
                        }
                    }
                }
            } catch (t: Throwable) {
                val msg = "AdMob SDK could not initialize: ${t.message ?: "check APPLICATION_ID in AndroidManifest.xml"}"
                Log.w(TAG, msg, t)
                val errorCallbacks: List<(String) -> Unit>
                val hadReadyCallbacks: Boolean
                synchronized(initLock) {
                    sdkInitializing.set(false)
                    errorCallbacks = pendingErrorCallbacks.toList()
                    hadReadyCallbacks = pendingReadyCallbacks.isNotEmpty()
                    pendingReadyCallbacks.clear()
                    pendingErrorCallbacks.clear()
                }
                withContext(Dispatchers.Main) {
                    if (errorCallbacks.isNotEmpty()) {
                        errorCallbacks.forEach { it(msg) }
                    } else if (hadReadyCallbacks) {
                        _state.value = RewardedAdLoadState.Unavailable(
                            "AdMob SDK could not initialize right now. Please try reloading."
                        )
                    }
                }
            }
        }
    }

    fun loadRewardedAd(
        context: Context,
        adUnitId: String = DEFAULT_TEST_REWARDED_AD_UNIT_ID,
        userId: String,
        customSessionData: String
    ) {
        val resolvedUnitId = adUnitId.trim().ifBlank { DEFAULT_TEST_REWARDED_AD_UNIT_ID }
        if (_state.value is RewardedAdLoadState.Loading && loadingUnitId == resolvedUnitId) return
        if (rewardedAd != null && loadedUnitId == resolvedUnitId) {
            _state.value = RewardedAdLoadState.Ready(
                adUnitId = resolvedUnitId,
                isTestUnit = resolvedUnitId == DEFAULT_TEST_REWARDED_AD_UNIT_ID
            )
            return
        }

        // Clear stale cached ad if admin changed the active ad unit or test mode in Firestore
        if (loadedUnitId != resolvedUnitId) {
            rewardedAd = null
            loadedUnitId = null
        }

        loadingUnitId = resolvedUnitId
        _state.value = RewardedAdLoadState.Loading
        val appContext = context.applicationContext

        initializeSdk(
            context = appContext,
            onError = { err ->
                loadingUnitId = null
                _state.value = RewardedAdLoadState.Unavailable(err)
            }
        ) {
            val adRequest = AdRequest.Builder().build()
            RewardedAd.load(
                appContext,
                resolvedUnitId,
                adRequest,
                object : RewardedAdLoadCallback() {
                    override fun onAdLoaded(ad: RewardedAd) {
                        val ssvOptions = ServerSideVerificationOptions.Builder()
                            .setUserId(userId)
                            .setCustomData(customSessionData)
                            .build()
                        ad.setServerSideVerificationOptions(ssvOptions)
                        rewardedAd = ad
                        loadedUnitId = resolvedUnitId
                        loadingUnitId = null
                        _state.value = RewardedAdLoadState.Ready(
                            adUnitId = resolvedUnitId,
                            isTestUnit = resolvedUnitId == DEFAULT_TEST_REWARDED_AD_UNIT_ID
                        )
                        Log.d(TAG, "AdMob RewardedAd loaded for unit $resolvedUnitId")
                    }

                    override fun onAdFailedToLoad(loadError: LoadAdError) {
                        rewardedAd = null
                        loadedUnitId = null
                        loadingUnitId = null
                        val message = "Ad unavailable (${loadError.code}): ${loadError.message}"
                        Log.w(TAG, message)
                        _state.value = RewardedAdLoadState.Unavailable(
                            "No rewarded ad available right now (Error ${loadError.code}). Verify internet connection and try reloading."
                        )
                    }
                }
            )
        }
    }

    /**
     * Admin diagnostic probe: performs a real Google Mobile Ads RewardedAd.load() against the
     * selected ad unit ID and reports genuine SDK response metadata or LoadAdError diagnostics.
     * Never grants coins or fakes ad views.
     */
    fun testAdConfiguration(
        context: Context,
        adUnitId: String,
        isTestMode: Boolean
    ) {
        val resolvedUnitId = adUnitId.trim()
        if (!AD_UNIT_ID_REGEX.matches(resolvedUnitId)) {
            _configTestState.value = AdConfigTestState.Failed(
                adUnitId = resolvedUnitId,
                isTestMode = isTestMode,
                errorCode = -1,
                message = "Invalid Rewarded Ad Unit ID format. Expected ca-app-pub-XXXXXXXXXXXXXXXX/XXXXXXXXXX."
            )
            return
        }

        _configTestState.value = AdConfigTestState.Testing(
            adUnitId = resolvedUnitId,
            isTestMode = isTestMode
        )
        val appContext = context.applicationContext

        initializeSdk(
            context = appContext,
            onError = { err ->
                _configTestState.value = AdConfigTestState.Failed(
                    adUnitId = resolvedUnitId,
                    isTestMode = isTestMode,
                    errorCode = -2,
                    message = err
                )
            }
        ) {
            val adRequest = AdRequest.Builder().build()
            RewardedAd.load(
                appContext,
                resolvedUnitId,
                adRequest,
                object : RewardedAdLoadCallback() {
                    override fun onAdLoaded(ad: RewardedAd) {
                        val responseInfo = ad.responseInfo
                        val adapterName = responseInfo.mediationAdapterClassName
                            ?.substringAfterLast('.')
                            ?: "Google Mobile Ads SDK"
                        val responseId = responseInfo.responseId?.take(18) ?: "verified"
                        _configTestState.value = AdConfigTestState.Success(
                            adUnitId = resolvedUnitId,
                            isTestMode = isTestMode,
                            adapterSummary = adapterName,
                            responseId = responseId
                        )
                        Log.d(TAG, "Admin AdMob diagnostic succeeded for $resolvedUnitId via $adapterName")
                    }

                    override fun onAdFailedToLoad(loadError: LoadAdError) {
                        _configTestState.value = AdConfigTestState.Failed(
                            adUnitId = resolvedUnitId,
                            isTestMode = isTestMode,
                            errorCode = loadError.code,
                            message = loadError.message
                        )
                        Log.w(TAG, "Admin AdMob diagnostic failed (${loadError.code}): ${loadError.message}")
                    }
                }
            )
        }
    }

    fun resetConfigTestState() {
        _configTestState.value = AdConfigTestState.Idle
    }

    fun showRewardedAd(
        activity: Activity,
        onEarnedReward: (adUnitId: String) -> Unit,
        onDismissedWithoutReward: () -> Unit,
        onFailedToShow: (String) -> Unit
    ) {
        val ad = rewardedAd
        val unitId = loadedUnitId ?: DEFAULT_TEST_REWARDED_AD_UNIT_ID
        if (ad == null) {
            onFailedToShow("Rewarded ad is not loaded yet. Tap Reload Ad first.")
            return
        }

        var earned = false
        ad.fullScreenContentCallback = object : FullScreenContentCallback() {
            override fun onAdDismissedFullScreenContent() {
                rewardedAd = null
                loadedUnitId = null
                _state.value = RewardedAdLoadState.Idle
                if (!earned) {
                    onDismissedWithoutReward()
                }
            }

            override fun onAdFailedToShowFullScreenContent(adError: AdError) {
                rewardedAd = null
                loadedUnitId = null
                _state.value = RewardedAdLoadState.Unavailable(adError.message)
                onFailedToShow("Could not display ad: ${adError.message}")
            }
        }

        ad.show(activity) { _ ->
            earned = true
            onEarnedReward(unitId)
        }
    }

    private companion object {
        const val TAG = "RewardedAdManager"
        val AD_UNIT_ID_REGEX = Regex("^ca-app-pub-[0-9]+/[0-9]+$")
    }
}
