package com.example.aimpwrapped

import com.example.aimpwrapped.service.BackgroundProtectionHelper
import com.example.aimpwrapped.service.LocationCaptureHelper
import com.example.aimpwrapped.ui.MemoryMapCluster
import com.example.aimpwrapped.ui.MusicMapClusterer
import com.example.aimpwrapped.ui.MusicMapPinRenderer
import kotlinx.coroutines.Job
import org.osmdroid.config.Configuration
import org.osmdroid.events.MapListener
import org.osmdroid.events.ScrollEvent
import org.osmdroid.events.ZoomEvent
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.tileprovider.tilesource.XYTileSource
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import kotlinx.coroutines.delay
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Marker
import kotlin.math.abs
import java.io.File

import android.Manifest
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.DatePickerDialog
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.aimpwrapped.data.AppDatabase
import com.example.aimpwrapped.data.ArtistStat
import com.example.aimpwrapped.data.ListeningHabits
import com.example.aimpwrapped.data.PeriodWrappedSummary
import com.example.aimpwrapped.data.PlayLogEntry
import com.example.aimpwrapped.data.TrackEntity
import com.example.aimpwrapped.databinding.ActivityMainBinding
import com.example.aimpwrapped.databinding.DialogEntityDetailBinding
import com.example.aimpwrapped.databinding.DialogListeningHabitsBinding
import com.example.aimpwrapped.databinding.DialogSettingsBackupBinding
import com.example.aimpwrapped.databinding.DialogWrappedStoryBinding
import com.example.aimpwrapped.databinding.ItemHomeArtistRowBinding
import com.example.aimpwrapped.databinding.ItemStoryTrackBinding
import com.example.aimpwrapped.ui.AlbumArtStorage
import com.example.aimpwrapped.ui.ArtistAdapter
import com.example.aimpwrapped.ui.AutoBackupManager
import com.example.aimpwrapped.ui.JsonBackupManager
import com.example.aimpwrapped.ui.LocalAudioArtResolver
import com.example.aimpwrapped.ui.OnlineCoverFetcher
import com.example.aimpwrapped.ui.PeriodCategory
import com.example.aimpwrapped.ui.PeriodTrendInfo
import com.example.aimpwrapped.ui.StatsDetailAndTrendsHelper
import com.example.aimpwrapped.ui.TopTrackAudioPlayer
import com.example.aimpwrapped.ui.TrackAdapter
import com.example.aimpwrapped.ui.TrackDurationCorrector
import com.example.aimpwrapped.ui.WrappedPeriodAdapter
import com.example.aimpwrapped.ui.WrappedPeriodCalculator
import com.example.aimpwrapped.ui.WrappedPeriodItem
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class MainActivity : AppCompatActivity() {

    private var activeSettingsSheetBinding: DialogSettingsBackupBinding? = null
    private var allGeolocatedEntries: List<PlayLogEntry> = emptyList()
    private var mapFilterTrackKey: String? = null
    private var selectedMapCluster: MemoryMapCluster? = null
    private var mapRenderJob: Job? = null
    private var mapHasCenteredInitially: Boolean = false
    private var lastRenderedMapZoom: Double = -1.0

    private val requestLocationPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val granted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        updateMapLocationBanner()
        activeSettingsSheetBinding?.let { refreshLocationProtectionUi(it) }
        if (granted) {
            LocationCaptureHelper.setLocationTrackingEnabled(this, true)
            centerMapOnBestAvailablePoint(animate = true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                !LocationCaptureHelper.hasBackgroundLocationPermission(this)
            ) {
                promptBackgroundLocationPermission()
            }
        }
    }

    private lateinit var binding: ActivityMainBinding
    private val trackDao by lazy { AppDatabase.getInstance(applicationContext).trackDao() }
    private val prefs by lazy { getSharedPreferences("aimp_wrapped_prefs", Context.MODE_PRIVATE) }

    private var pendingArtTargetTitle: String? = null
    private var pendingArtTargetArtist: String? = null

    private var currentHeroTopTrack: TrackEntity? = null
    private var latestSortedArtists: List<ArtistStat> = emptyList()
    private var latestSinceDurationMs: Long = 0L
    private var earliestDayStartMs: Long = 0L
    private var quickTopLimit: Int = 3
    private var equalizerAnimatorSet: AnimatorSet? = null
    private var isUserSeekingHero = false
    private var lastDisplayedTotalPlays = -1
    private var lastDisplayedUniqueTracks = -1
    private var latestBackupStatusText = AppLocale.tr("Checking…", "Vérification…", "Проверка…")
    private var trendsByPeriodKey: Map<String, PeriodTrendInfo> = emptyMap()
    private var lastForegroundSyncMs: Long = 0L

    private val trackAdapter = TrackAdapter(
        onTrackClick = { track ->
            toggleTrackAudioWithFeedback(track.title, track.artist)
        },
        onTrackLongClick = { track ->
            promptTrackActions(title = track.title, artist = track.artist)
        }
    )

    private val artistAdapter = ArtistAdapter { artist ->
        val activeSince = sinceTimestampFlow.value
        val hasDateFilter = activeSince > earliestDayStartMs && earliestDayStartMs > 0L
        val label = if (hasDateFilter) {
            AppLocale.tr("Since ${SimpleDateFormat("MMM d, yyyy", Locale.ENGLISH).format(Date(activeSince))}", "Depuis le ${SimpleDateFormat("dd/MM/yyyy", Locale.FRENCH).format(Date(activeSince))}", "С ${SimpleDateFormat("dd.MM.yyyy", AppLocale.locale()).format(Date(activeSince))}")
        } else {
            null
        }
        showArtistDetailDialog(
            artistName = artist.artist,
            startMs = if (hasDateFilter) activeSince else 0L,
            endMs = Long.MAX_VALUE,
            periodLabel = label
        )
    }

    private val wrappedAdapter = WrappedPeriodAdapter { item ->
        showWrappedSummaryDialog(item.summary, isAutomatic = false, onDismiss = null)
    }

    private val mainSectionFlow = MutableStateFlow(SECTION_HOME)
    private val rankingsSubTabFlow = MutableStateFlow(SUBTAB_TRACKS)
    private val searchQueryFlow = MutableStateFlow("")
    private val sortModeFlow = MutableStateFlow(SORT_PLAYS)
    private val sinceTimestampFlow = MutableStateFlow(0L)
    private val wrappedCategoryFilterFlow = MutableStateFlow<PeriodCategory?>(null)
    private val allWrappedItemsFlow = MutableStateFlow<List<WrappedPeriodItem>>(emptyList())

    private var latestHabits: ListeningHabits? = null
    private var selectedDailyStatsDayStartMs: Long = 0L
    private var latestDailySummary: com.example.aimpwrapped.data.PeriodWrappedSummary? = null

    private val requestAudioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            scanExistingLibraryCovers()
        }
    }

    private val pickCustomArtLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        val artist = pendingArtTargetArtist
        val title = pendingArtTargetTitle
        if (uri != null && !artist.isNullOrBlank()) {
            lifecycleScope.launch {
                val ok = AlbumArtStorage.saveCustomArtFromUri(this@MainActivity, title, artist, uri)
                Toast.makeText(
                    this@MainActivity,
                    if (ok) AppLocale.tr("Cover saved!", "Pochette enregistrée !", "Обложка сохранена!") else AppLocale.tr("Unable to load this image.", "Impossible de charger cette image.", "Не удалось загрузить изображение."),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private val exportDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            exportDatabaseToUri(uri)
        }
    }

    private val importDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            promptImportMode(uri)
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrapContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        initOsmdroidConfiguration()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setupMusicMap()

        initDurationUnitPreference()
        initQuickTopLimitPreference()
        AlbumArtStorage.purgeLegacyPlaceholderCacheIfNeeded(this)
        lifecycleScope.launch(Dispatchers.IO) { purgeZeroByteArtFiles() }
        applyEdgeToEdgeInsets()
        initSinceDate()
        initDailyListeningCard()
        setupUiControls()
        switchMainSection(SECTION_HOME)
        runHomeEntranceAnimation()
        observeDatabase()
        observeRecentHistory()
        checkAutomaticPeriodSummaries()
        triggerWeeklyAutoBackup(force = false)
        ensureAudioPermissionAndScanCovers()
    }

    private fun observeRecentHistory() {
        val optionButtons = listOf(
            5 to binding.btnHistoryLimit5,
            10 to binding.btnHistoryLimit10,
            20 to binding.btnHistoryLimit20,
            30 to binding.btnHistoryLimit30
        )
        val validLimits = optionButtons.map { it.first }
        val savedLimit = prefs.getInt("recent_history_limit", 10).let { if (it in validLimits) it else 10 }
        val limitFlow = kotlinx.coroutines.flow.MutableStateFlow(savedLimit)

        fun updateLimitButtons(selected: Int) {
            val activeBg = android.content.res.ColorStateList.valueOf(
                androidx.core.content.ContextCompat.getColor(this, R.color.wrapped_green)
            )
            val activeText = androidx.core.content.ContextCompat.getColor(this, R.color.bg_primary)
            val inactiveText = androidx.core.content.ContextCompat.getColor(this, R.color.text_secondary)

            for ((value, btn) in optionButtons) {
                if (value == selected) {
                    btn.setBackgroundResource(R.drawable.bg_pill_badge)
                    btn.backgroundTintList = activeBg
                    btn.setTextColor(activeText)
                } else {
                    btn.background = null
                    btn.backgroundTintList = null
                    btn.setTextColor(inactiveText)
                }
            }
        }

        fun applyHistoryLimit(newLimit: Int) {
            val normalized = if (newLimit in validLimits) newLimit else 10
            prefs.edit().putInt("recent_history_limit", normalized).apply()
            updateLimitButtons(normalized)
            limitFlow.value = normalized
        }

        updateLimitButtons(savedLimit)
        for ((value, btn) in optionButtons) {
            btn.setOnClickListener { applyHistoryLimit(value) }
        }

        lifecycleScope.launch {
            kotlinx.coroutines.flow.combine(trackDao.observeTotalPlays(), limitFlow) { _, limit ->
                limit
            }.collect { limit ->
                val recent = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    trackDao.getRecentPlays(limit)
                }
                if (recent.isEmpty()) {
                    binding.tvRecentHistoryEmpty.visibility = android.view.View.VISIBLE
                    binding.containerRecentHistory.visibility = android.view.View.GONE
                } else {
                    binding.tvRecentHistoryEmpty.visibility = android.view.View.GONE
                    binding.containerRecentHistory.visibility = android.view.View.VISIBLE
                    binding.containerRecentHistory.removeAllViews()

                    val density = resources.displayMetrics.density
                    val timeFmt = java.text.SimpleDateFormat("HH:mm", AppLocale.locale())
                    val dateTimeFmt = java.text.SimpleDateFormat(when (AppLocale.getLanguage()) { AppLocale.LANG_FR -> "dd/MM HH:mm"; AppLocale.LANG_RU -> "dd.MM HH:mm"; else -> "MM/dd HH:mm" }, AppLocale.locale())
                    val todayCal = java.util.Calendar.getInstance()
                    val entryCal = java.util.Calendar.getInstance()

                    recent.forEachIndexed { index, entry ->
                        val row = android.widget.LinearLayout(this@MainActivity).apply {
                            orientation = android.widget.LinearLayout.HORIZONTAL
                            gravity = android.view.Gravity.CENTER_VERTICAL
                            setPadding(0, (7 * density).toInt(), 0, (7 * density).toInt())
                            isClickable = true
                            isFocusable = true
                            setOnClickListener { promptTrackActions(entry.title, entry.artist) }
                        }

                        val rankView = android.widget.TextView(this@MainActivity).apply {
                            layoutParams = android.widget.LinearLayout.LayoutParams((30 * density).toInt(), android.widget.LinearLayout.LayoutParams.WRAP_CONTENT)
                            text = "#${index + 1}"
                            textSize = 12f
                            setTypeface(null, android.graphics.Typeface.BOLD)
                            setTextColor(
                                androidx.core.content.ContextCompat.getColor(
                                    this@MainActivity,
                                    if (index == 0) R.color.wrapped_green else R.color.text_muted
                                )
                            )
                        }

                        val textCol = android.widget.LinearLayout(this@MainActivity).apply {
                            orientation = android.widget.LinearLayout.VERTICAL
                            layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                                marginEnd = (8 * density).toInt()
                            }
                        }

                        val titleView = android.widget.TextView(this@MainActivity).apply {
                            text = entry.title
                            textSize = 14f
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                            setTypeface(null, android.graphics.Typeface.BOLD)
                            setTextColor(androidx.core.content.ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                        }

                        val artistView = android.widget.TextView(this@MainActivity).apply {
                            text = AppLocale.displayArtist(entry.artist)
                            textSize = 12f
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                            setTextColor(androidx.core.content.ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                        }

                        textCol.addView(titleView)
                        textCol.addView(artistView)

                        entryCal.timeInMillis = entry.playedAt
                        val isToday = todayCal.get(java.util.Calendar.YEAR) == entryCal.get(java.util.Calendar.YEAR) &&
                            todayCal.get(java.util.Calendar.DAY_OF_YEAR) == entryCal.get(java.util.Calendar.DAY_OF_YEAR)
                        val dateLabel = if (isToday) {
                            AppLocale.tr("Today ${timeFmt.format(java.util.Date(entry.playedAt))}", "Auj. ${timeFmt.format(java.util.Date(entry.playedAt))}", "Сегодня ${timeFmt.format(java.util.Date(entry.playedAt))}")
                        } else {
                            dateTimeFmt.format(java.util.Date(entry.playedAt))
                        }

                        val timeView = android.widget.TextView(this@MainActivity).apply {
                            text = dateLabel
                            textSize = 11f
                            setTextColor(
                                androidx.core.content.ContextCompat.getColor(
                                    this@MainActivity,
                                    if (isToday) R.color.wrapped_gold else R.color.text_secondary
                                )
                            )
                        }

                        row.addView(rankView)
                        row.addView(textCol)
                        row.addView(timeView)
                        binding.containerRecentHistory.addView(row)

                        if (index < recent.lastIndex) {
                            val divider = android.view.View(this@MainActivity).apply {
                                layoutParams = android.widget.LinearLayout.LayoutParams(
                                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                                    1
                                )
                                setBackgroundColor(androidx.core.content.ContextCompat.getColor(this@MainActivity, R.color.stroke_subtle))
                            }
                            binding.containerRecentHistory.addView(divider)
                        }
                    }
                }
            }
        }
    }
    override fun onResume() {
        super.onResume()
        BackgroundProtectionHelper.ensureListenerBound(this)
        activeSettingsSheetBinding?.let {
            refreshBatteryProtectionUi(it)
            refreshLocationProtectionUi(it)
        }
        updateMapLocationBanner()
        if (mainSectionFlow.value == SECTION_MAP) {
            binding.osmMapView.onResume()
            reloadMapMemories(autoCenter = false)
        }
        updatePermissionBanner()
        refreshDailyListeningCard()
        refreshHabitsCard()
        refreshWrappedArchive()

        val now = System.currentTimeMillis()
        if (now - lastForegroundSyncMs >= 15_000L) {
            lastForegroundSyncMs = now
            lifecycleScope.launch {
                TrackDurationCorrector.recalibrateAllTracks(this@MainActivity, trackDao)
            }
            lifecycleScope.launch {
                OnlineCoverFetcher.runDailyAutoCoverSyncIfNeeded(this@MainActivity, trackDao, force = false)
            }
            if (LocalAudioArtResolver.hasAudioPermission(this)) {
                scanExistingLibraryCovers()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        TopTrackAudioPlayer.pause()
        binding.osmMapView.onPause()
    }

    private fun stabilizeRecyclerViews(view: android.view.View) {
        if (view is androidx.recyclerview.widget.RecyclerView) {
            view.itemAnimator = null
            view.addOnChildAttachStateChangeListener(object : androidx.recyclerview.widget.RecyclerView.OnChildAttachStateChangeListener {
                override fun onChildViewAttachedToWindow(child: android.view.View) {
                    child.animate().cancel()
                    child.alpha = 1f
                    child.visibility = android.view.View.VISIBLE
                    child.translationX = 0f
                    child.translationY = 0f
                    child.scaleX = 1f
                    child.scaleY = 1f
                }

                override fun onChildViewDetachedFromWindow(child: android.view.View) {}
            })
        } else if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                stabilizeRecyclerViews(view.getChildAt(i))
            }
        }
    }

    override fun onDestroy() {
        equalizerAnimatorSet?.cancel()
        mapRenderJob?.cancel()
        TopTrackAudioPlayer.stop()
        binding.osmMapView.onDetach()
        super.onDestroy()
    }

    private fun initDurationUnitPreference() {
        val useMinutes = prefs.getBoolean(KEY_DURATION_IN_MINUTES, true)
        WrappedPeriodCalculator.useMinutesOnly = useMinutes
        updateDurationUnitBadge(useMinutes)
    }

    private fun initQuickTopLimitPreference() {
        val saved = prefs.getInt(KEY_QUICK_TOP_LIMIT, 3)
        quickTopLimit = if (saved in listOf(3, 5, 10)) saved else 3
        binding.tvTopArtistsTitle.text = AppLocale.tr("Top $quickTopLimit Artists", "Top $quickTopLimit Artistes", "Топ-$quickTopLimit исполнителей")
    }

    private fun setQuickTopLimit(limit: Int) {
        val normalized = if (limit in listOf(3, 5, 10)) limit else 3
        quickTopLimit = normalized
        prefs.edit().putInt(KEY_QUICK_TOP_LIMIT, normalized).apply()
        binding.tvTopArtistsTitle.text = AppLocale.tr("Top $normalized Artists", "Top $normalized Artistes", "Топ-$normalized исполнителей")
        renderTopArtists(latestSortedArtists, sortModeFlow.value == SORT_DURATION)
    }

    private fun setDurationUnit(useMinutes: Boolean) {
        WrappedPeriodCalculator.useMinutesOnly = useMinutes
        prefs.edit().putBoolean(KEY_DURATION_IN_MINUTES, useMinutes).apply()
        updateDurationUnitBadge(useMinutes)

        binding.tvSinceDuration.text = WrappedPeriodCalculator.formatDuration(latestSinceDurationMs)
        val byDuration = sortModeFlow.value == SORT_DURATION
        renderHeroTopTrack(currentHeroTopTrack, byDuration)
        renderTopArtists(latestSortedArtists, byDuration)
        refreshDailyListeningCard()
        refreshHabitsCard()
        trackAdapter.notifyDataSetChanged()
        artistAdapter.notifyDataSetChanged()
        wrappedAdapter.notifyDataSetChanged()
    }

    private fun updateDurationUnitBadge(useMinutes: Boolean) {
        binding.btnToggleDurationUnit.text = if (useMinutes) AppLocale.tr("Minutes ⇄", "Minutes ⇄", "Минуты ⇄") else AppLocale.tr("Hours ⇄", "Heures ⇄", "Часы ⇄")
    }

    private fun runHomeEntranceAnimation() {
        val container = binding.homeContentContainer
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i)
            child.alpha = 0f
            child.translationY = 24f
            child.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(340L)
                .setStartDelay(i * 45L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }

    private fun animateIntCounter(textView: TextView, fromValue: Int, toValue: Int) {
        if (fromValue == toValue) {
            textView.text = toValue.toString()
            return
        }
        val start = if (fromValue < 0) 0 else fromValue
        ValueAnimator.ofInt(start, toValue).apply {
            duration = 600L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                textView.text = (anim.animatedValue as Int).toString()
            }
            start()
        }
    }

    private fun startEqualizerAnimation() {
        binding.layoutHeroEqualizer.visibility = View.VISIBLE
        if (equalizerAnimatorSet?.isRunning == true) return

        val bars = listOf(binding.barEq1, binding.barEq2, binding.barEq3)
        val durations = listOf(380L, 470L, 330L)
        val animators = bars.mapIndexed { idx, bar ->
            bar.pivotY = 14f * resources.displayMetrics.density
            ObjectAnimator.ofFloat(bar, View.SCALE_Y, 0.25f, 1.0f, 0.4f, 0.9f).apply {
                duration = durations[idx]
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = AccelerateDecelerateInterpolator()
            }
        }

        equalizerAnimatorSet = AnimatorSet().apply {
            playTogether(animators)
            start()
        }
    }

    private fun stopEqualizerAnimation() {
        equalizerAnimatorSet?.cancel()
        equalizerAnimatorSet = null
        binding.layoutHeroEqualizer.visibility = View.INVISIBLE
    }

    private fun toggleTrackAudioWithFeedback(title: String, artist: String) {
        if (!LocalAudioArtResolver.hasAudioPermission(this)) {
            ensureAudioPermissionAndScanCovers()
            Toast.makeText(
                this,
                AppLocale.tr("Allow Music and audio access to play the track.", "Autorisez l'accès à Musique et audio pour écouter le morceau.", "Разрешите доступ к музыке и аудио, чтобы воспроизвести трек."),
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val started = TopTrackAudioPlayer.toggleTrack(this, title, artist, startAtHook = true)
        if (!started) {
            Toast.makeText(
                this,
                AppLocale.tr("Local audio file not found for \"$title\".", "Fichier audio introuvable localement pour « $title ».", "Локальный аудиофайл для «$title» не найден."),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun ensureAudioPermissionAndScanCovers() {
        if (LocalAudioArtResolver.hasAudioPermission(this)) {
            scanExistingLibraryCovers()
        } else {
            val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.READ_MEDIA_AUDIO
            } else {
                Manifest.permission.READ_EXTERNAL_STORAGE
            }
            requestAudioPermissionLauncher.launch(perm)
        }
    }

    private fun scanExistingLibraryCovers() {
        lifecycleScope.launch {
            val tracks = withContext(Dispatchers.IO) { trackDao.getAllTracksOnce() }
            if (tracks.isNotEmpty()) {
                AlbumArtStorage.scanAllTracksArt(this@MainActivity, tracks)
            }
        }
    }

    private fun promptTrackActions(title: String, artist: String) {
        val options = arrayOf(
            AppLocale.tr("Track details", "Fiche détaillée du morceau", "Подробнее о треке"),
            AppLocale.tr("Artist details", "Fiche détaillée de l'artiste", "Подробнее об исполнителе"),
            AppLocale.tr("Change album cover", "Changer la pochette d'album", "Изменить обложку альбома")
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("$title — $artist")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showTrackDetailDialog(title, artist)
                    1 -> showArtistDetailDialog(artist)
                    2 -> {
                        pendingArtTargetTitle = title
                        pendingArtTargetArtist = artist
                        pickCustomArtLauncher.launch("image/*")
                    }
                }
            }
            .show()
    }

    private fun promptPickCustomCover(title: String?, artist: String) {
        val label = if (title != null) "$title — $artist" else artist
        MaterialAlertDialogBuilder(this)
            .setTitle(AppLocale.tr("Album cover", "Pochette d'album", "Обложка альбома"))
            .setMessage(AppLocale.tr("Choose an image from your gallery for:\n$label", "Choisir une image depuis votre galerie pour :\n$label", "Выберите изображение из галереи для:\n$label"))
            .setPositiveButton(AppLocale.tr("Choose image", "Choisir une image", "Выбрать изображение")) { _, _ ->
                pendingArtTargetTitle = title
                pendingArtTargetArtist = artist
                pickCustomArtLauncher.launch("image/*")
            }
            .setNegativeButton(AppLocale.tr("Cancel", "Annuler", "Отмена"), null)
            .show()
    }

    private fun showArtistDetailDialog(
        artistName: String,
        startMs: Long = 0L,
        endMs: Long = Long.MAX_VALUE,
        periodLabel: String? = null
    ) {
        val dialog = BottomSheetDialog(this@MainActivity)
        val sheetBinding = DialogEntityDetailBinding.inflate(LayoutInflater.from(this@MainActivity))
        dialog.setContentView(sheetBinding.root)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED

        var showAllTime = (startMs <= 0L && endMs == Long.MAX_VALUE)

        fun loadAndRenderArtistScope() {
            lifecycleScope.launch {
                val byDuration = sortModeFlow.value == SORT_DURATION
                val effStart = if (showAllTime) 0L else startMs
                val effEnd = if (showAllTime) Long.MAX_VALUE else endMs

                val detail = withContext(Dispatchers.IO) {
                    val tracks = trackDao.getAllTracksOnce()
                    val history = trackDao.getAllHistoryOnce()
                    StatsDetailAndTrendsHelper.buildArtistDetail(
                        artistName = artistName,
                        allTracks = tracks,
                        allHistory = history,
                        sortByDuration = byDuration,
                        startMs = effStart,
                        endMs = effEnd
                    )
                }

                sheetBinding.tvDetailBadge.text = AppLocale.tr("ARTIST PROFILE", "FICHE ARTISTE", "ПРОФИЛЬ ИСПОЛНИТЕЛЯ")
                sheetBinding.tvDetailTitle.text = detail.title
                sheetBinding.tvDetailSubtitle.text = detail.subtitle
                sheetBinding.tvDetailTotalDuration.text = WrappedPeriodCalculator.formatDuration(detail.totalDurationMs)
                sheetBinding.tvDetailTotalPlays.text = detail.totalPlays.toString()
                sheetBinding.tvDetailFirstListen.text = detail.firstListenLabel
                sheetBinding.tvDetailBestDayValue.text = detail.bestDayPrimaryLabel
                sheetBinding.tvDetailBestDayDate.text = detail.bestDayDateLabel

                if (periodLabel != null) {
                    sheetBinding.tvDetailPeriodScope.isVisible = true
                    sheetBinding.tvDetailPeriodScope.text = if (showAllTime) {
                        AppLocale.tr("📅 All-time history  •  Back to: $periodLabel ⇄", "📅 Tout l'historique  •  Revenir à : $periodLabel ⇄", "📅 Вся история  •  Назад к: $periodLabel ⇄")
                    } else {
                        AppLocale.tr("📅 $periodLabel  •  View all-time history ⇄", "📅 $periodLabel  •  Voir tout l'historique ⇄", "📅 $periodLabel  •  Показать всю историю ⇄")
                    }
                } else {
                    sheetBinding.tvDetailPeriodScope.isVisible = false
                }

                AlbumArtStorage.bindArtistArt(sheetBinding.ivDetailArt, detail.title)

                val topTrack = detail.rankedTracks.firstOrNull()
                if (topTrack != null) {
                    sheetBinding.btnDetailPlay.isVisible = true
                    sheetBinding.btnDetailPlay.text = AppLocale.tr("▶ Play #1", "▶ Écouter #1", "▶ Слушать #1")
                    sheetBinding.btnDetailPlay.setOnClickListener {
                        toggleTrackAudioWithFeedback(topTrack.title, topTrack.artist)
                    }
                } else {
                    sheetBinding.btnDetailPlay.isVisible = false
                }

                sheetBinding.btnDetailChangeArt.setOnClickListener {
                    dialog.dismiss()
                    promptPickCustomCover(title = null, artist = detail.title)
                }

                if (detail.rankedTracks.isEmpty()) {
                    sheetBinding.layoutDetailTracksSection.isVisible = false
                } else {
                    sheetBinding.layoutDetailTracksSection.isVisible = true
                    sheetBinding.tvDetailTracksHeader.text = AppLocale.tr("TRACKS PLAYED (${detail.rankedTracks.size})", "MORCEAUX ÉCOUTÉS (${detail.rankedTracks.size})", "ПРОСЛУШАННЫЕ ТРЕКИ (${detail.rankedTracks.size})")
                    sheetBinding.containerDetailTracks.removeAllViews()
                    detail.rankedTracks.forEachIndexed { idx, track ->
                        val rowBinding = ItemStoryTrackBinding.inflate(
                            LayoutInflater.from(this@MainActivity),
                            sheetBinding.containerDetailTracks,
                            false
                        )
                        rowBinding.tvStoryTrackRank.text = "#${idx + 1}"
                        rowBinding.tvStoryTrackName.text = track.title
                        rowBinding.tvStoryTrackArtist.text =
                            "${formatPlays(track.playCount)} • ${WrappedPeriodCalculator.formatDuration(track.totalDurationMs)}"
                        rowBinding.tvStoryTrackMetric.text = if (byDuration) {
                            WrappedPeriodCalculator.formatDuration(track.totalDurationMs)
                        } else {
                            formatPlays(track.playCount)
                        }
                        AlbumArtStorage.bindTrackArt(rowBinding.ivStoryTrackArt, track.title, track.artist)
                        rowBinding.root.setOnClickListener {
                            toggleTrackAudioWithFeedback(track.title, track.artist)
                        }
                        rowBinding.root.setOnLongClickListener {
                            dialog.dismiss()
                            showTrackDetailDialog(track.title, track.artist)
                            true
                        }
                        sheetBinding.containerDetailTracks.addView(rowBinding.root)
                    }
                }
            }
        }

        sheetBinding.tvDetailPeriodScope.setOnClickListener {
            showAllTime = !showAllTime
            loadAndRenderArtistScope()
        }

        sheetBinding.btnCloseEntityDetail.setOnClickListener { dialog.dismiss() }
        loadAndRenderArtistScope()
        dialog.show()
    }

    private fun showTrackDetailDialog(title: String, artistName: String) {
        lifecycleScope.launch {
            val detail = withContext(Dispatchers.IO) {
                val tracks = trackDao.getAllTracksOnce()
                val history = trackDao.getAllHistoryOnce()
                StatsDetailAndTrendsHelper.buildTrackDetail(title, artistName, tracks, history)
            }

            val dialog = BottomSheetDialog(this@MainActivity)
            val sheetBinding = DialogEntityDetailBinding.inflate(LayoutInflater.from(this@MainActivity))
            dialog.setContentView(sheetBinding.root)
            dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED

            sheetBinding.tvDetailBadge.text = AppLocale.tr("TRACK PROFILE", "FICHE MORCEAU", "ПРОФИЛЬ ТРЕКА")
            sheetBinding.tvDetailTitle.text = detail.title
            sheetBinding.tvDetailSubtitle.text = detail.subtitle
            sheetBinding.tvDetailTotalDuration.text = WrappedPeriodCalculator.formatDuration(detail.totalDurationMs)
            sheetBinding.tvDetailTotalPlays.text = detail.totalPlays.toString()
            sheetBinding.tvDetailFirstListen.text = detail.firstListenLabel
            sheetBinding.tvDetailBestDayValue.text = detail.bestDayPrimaryLabel
            sheetBinding.tvDetailBestDayDate.text = detail.bestDayDateLabel
            sheetBinding.layoutDetailTracksSection.isVisible = false

            AlbumArtStorage.bindTrackArt(sheetBinding.ivDetailArt, detail.title, detail.subtitle)

            sheetBinding.btnDetailPlay.isVisible = true
            sheetBinding.btnDetailPlay.text = AppLocale.tr("▶ Play", "▶ Écouter", "▶ Слушать")
            sheetBinding.btnDetailPlay.setOnClickListener {
                toggleTrackAudioWithFeedback(detail.title, detail.subtitle)
            }

            sheetBinding.btnDetailChangeArt.setOnClickListener {
                dialog.dismiss()
                promptPickCustomCover(title = detail.title, artist = detail.subtitle)
            }

            sheetBinding.btnCloseEntityDetail.setOnClickListener { dialog.dismiss() }
            dialog.show()
        }
    }

    private fun applyEdgeToEdgeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.topHeaderBar.updatePadding(top = systemBars.top + 10)
            binding.rootContainer.updatePadding(bottom = systemBars.bottom)
            insets
        }
    }

    private fun computeDayStartMs(rawMs: Long?): Long {
        return Calendar.getInstance().apply {
            if (rawMs != null) timeInMillis = rawMs
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    private fun initSinceDate() {
        lifecycleScope.launch {
            val earliest = withContext(Dispatchers.IO) { trackDao.getEarliestPlayTimestamp() }
            earliestDayStartMs = if (earliest != null) computeDayStartMs(earliest) else 0L
            val saved = prefs.getLong(KEY_SINCE_TIMESTAMP, -1L)
            if (saved > 0L) {
                updateSinceTimestamp(saved, persistExplicitChoice = false)
            } else {
                val defaultStart = if (earliest != null) earliestDayStartMs else computeDayStartMs(null)
                updateSinceTimestamp(defaultStart, persistExplicitChoice = false)
            }
        }
    }

    private fun resetSinceDateToEarliest() {
        lifecycleScope.launch {
            val earliest = withContext(Dispatchers.IO) { trackDao.getEarliestPlayTimestamp() }
            earliestDayStartMs = if (earliest != null) computeDayStartMs(earliest) else 0L
            prefs.edit().remove(KEY_SINCE_TIMESTAMP).apply()
            val defaultStart = if (earliest != null) earliestDayStartMs else computeDayStartMs(null)
            updateSinceTimestamp(defaultStart, persistExplicitChoice = false)
        }
    }

    private fun updateSinceTimestamp(timestampMs: Long, persistExplicitChoice: Boolean) {
        sinceTimestampFlow.value = timestampMs
        if (persistExplicitChoice) {
            prefs.edit().putLong(KEY_SINCE_TIMESTAMP, timestampMs).apply()
        }
        val formatted = SimpleDateFormat(AppLocale.tr("MMM d, yyyy", "dd/MM/yyyy", "dd.MM.yyyy"), AppLocale.locale()).format(Date(timestampMs))
        binding.tvSinceDateBadge.text = AppLocale.tr("Since $formatted", "Depuis le $formatted", "С $formatted")
        binding.btnRankingsSinceDate.text = AppLocale.tr("📅 Since $formatted", "📅 Depuis le $formatted", "📅 С $formatted")
        binding.btnRankingsResetDate.isVisible = earliestDayStartMs > 0L && timestampMs > earliestDayStartMs
    }

    private fun setupUiControls() {
        binding.btnEnableNotifications.setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        binding.btnOpenSettings.setOnClickListener {
            showSettingsAndBackupDialog()
        }

        binding.navTabHome.setOnClickListener { switchMainSection(SECTION_HOME) }
        binding.navTabRankings.setOnClickListener { switchMainSection(SECTION_RANKINGS) }
        binding.navTabWrapped.setOnClickListener { switchMainSection(SECTION_WRAPPED) }
        binding.navTabMap.setOnClickListener { switchMainSection(SECTION_MAP) }

        binding.btnToggleDurationUnit.setOnClickListener {
            setDurationUnit(!WrappedPeriodCalculator.useMinutesOnly)
        }

        binding.cardSinceDuration.setOnClickListener {
            openSinceDatePicker()
        }

        binding.btnRankingsSinceDate.setOnClickListener {
            openSinceDatePicker()
        }

        binding.btnRankingsResetDate.setOnClickListener {
            resetSinceDateToEarliest()
        }

        binding.cardListeningHabits.setOnClickListener {
            showDetailedHabitsDialog()
        }

        binding.cardHeroTopTrack.setOnClickListener {
            val top = currentHeroTopTrack ?: return@setOnClickListener
            showTrackDetailDialog(top.title, top.artist)
        }

        binding.btnHeroPlayPause.setOnClickListener {
            val top = currentHeroTopTrack ?: return@setOnClickListener
            toggleTrackAudioWithFeedback(top.title, top.artist)
        }

        binding.seekHeroAudio.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    binding.tvHeroAudioTime.text = formatShortTime(progress)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isUserSeekingHero = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isUserSeekingHero = false
                seekBar?.let { TopTrackAudioPlayer.seekTo(it.progress) }
            }
        })

        binding.btnMiniPlayPause.setOnClickListener {
            val state = TopTrackAudioPlayer.playbackStateFlow.value
            if (state.isPlaying) {
                TopTrackAudioPlayer.pause()
            } else {
                TopTrackAudioPlayer.resume()
            }
        }

        binding.btnMiniStop.setOnClickListener {
            TopTrackAudioPlayer.stop()
        }

        binding.btnSubTabTracks.setOnClickListener {
            switchRankingsSubTab(SUBTAB_TRACKS)
        }
        binding.btnSubTabArtists.setOnClickListener {
            switchRankingsSubTab(SUBTAB_ARTISTS)
        }

        val toggleSortAction = View.OnClickListener {
            val nextMode = if (sortModeFlow.value == SORT_PLAYS) SORT_DURATION else SORT_PLAYS
            setSortMode(nextMode)
        }
        binding.btnToggleSortRankings.setOnClickListener(toggleSortAction)
        binding.btnToggleSortWrapped.setOnClickListener(toggleSortAction)

        binding.etSearch.doAfterTextChanged { text ->
            val q = text?.toString().orEmpty().trim()
            searchQueryFlow.value = q
            binding.btnClearSearch.isVisible = q.isNotEmpty()
        }

        binding.btnClearSearch.setOnClickListener {
            binding.etSearch.setText("")
        }

        binding.rvRankings.layoutManager = LinearLayoutManager(this)
        binding.rvRankings.adapter = trackAdapter

        binding.chipWrappedAll.setOnClickListener { setWrappedCategoryFilter(null) }
        binding.chipWrappedSeasons.setOnClickListener { setWrappedCategoryFilter(PeriodCategory.SEASON) }
        binding.chipWrappedMonths.setOnClickListener { setWrappedCategoryFilter(PeriodCategory.MONTH) }
        binding.chipWrappedYears.setOnClickListener { setWrappedCategoryFilter(PeriodCategory.YEAR) }

        binding.rvWrapped.layoutManager = LinearLayoutManager(this)
        binding.rvWrapped.adapter = wrappedAdapter

        updateSortPillText(SORT_PLAYS)
        updateWrappedFilterChipsAppearance(null)
    }

    private fun switchMainSection(section: Int) {
        mainSectionFlow.value = section
        binding.scrollHomeView.isVisible = section == SECTION_HOME
        binding.layoutRankingsView.isVisible = section == SECTION_RANKINGS
        binding.layoutWrappedView.isVisible = section == SECTION_WRAPPED
        binding.layoutMapView.isVisible = section == SECTION_MAP

        binding.tvHeaderSubtitle.text = when (section) {
            SECTION_HOME -> AppLocale.tr("Overview", "Vue d'ensemble", "Обзор")
            SECTION_RANKINGS -> AppLocale.tr("Your tracks & artists", "Vos titres & artistes", "Ваши треки и исполнители")
            SECTION_WRAPPED -> AppLocale.tr("Your periodic summaries", "Vos bilans périodiques", "Ваши периодические итоги")
            else -> AppLocale.tr("Your listening map", "Votre carte des écoutes", "Ваша карта прослушиваний")
        }

        val green = ContextCompat.getColor(this, R.color.wrapped_green)
        val secondary = ContextCompat.getColor(this, R.color.text_secondary)
        val activeBg = ContextCompat.getColorStateList(this, R.color.bg_surface_elevated)

        val navItems = listOf(
            Triple(binding.navTabHome, binding.ivNavHome, binding.tvNavHome),
            Triple(binding.navTabRankings, binding.ivNavRankings, binding.tvNavRankings),
            Triple(binding.navTabWrapped, binding.ivNavWrapped, binding.tvNavWrapped),
            Triple(binding.navTabMap, binding.ivNavMap, binding.tvNavMap)
        )

        if (section == SECTION_MAP) {
            binding.osmMapView.onResume()
            updateMapLocationBanner()
            reloadMapMemories(autoCenter = !mapHasCenteredInitially)
        }

        navItems.forEachIndexed { index, (container, icon, label) ->
            val isSelected = index == section
            if (isSelected) {
                container.setBackgroundResource(R.drawable.bg_pill_badge)
                container.backgroundTintList = activeBg
                icon.imageTintList = ColorStateList.valueOf(green)
                label.setTextColor(green)
            } else {
                container.background = null
                icon.imageTintList = ColorStateList.valueOf(secondary)
                label.setTextColor(secondary)
            }
        }
    }

    private fun switchRankingsSubTab(subTab: Int) {
        rankingsSubTabFlow.value = subTab
        val green = ContextCompat.getColor(this, R.color.wrapped_green)
        val darkBg = ContextCompat.getColor(this, R.color.bg_primary)
        val secondary = ContextCompat.getColor(this, R.color.text_secondary)

        if (subTab == SUBTAB_TRACKS) {
            binding.btnSubTabTracks.setBackgroundResource(R.drawable.bg_pill_badge)
            binding.btnSubTabTracks.backgroundTintList = ColorStateList.valueOf(green)
            binding.btnSubTabTracks.setTextColor(darkBg)

            binding.btnSubTabArtists.background = null
            binding.btnSubTabArtists.setTextColor(secondary)
            binding.rvRankings.adapter = trackAdapter
        } else {
            binding.btnSubTabArtists.setBackgroundResource(R.drawable.bg_pill_badge)
            binding.btnSubTabArtists.backgroundTintList = ColorStateList.valueOf(green)
            binding.btnSubTabArtists.setTextColor(darkBg)

            binding.btnSubTabTracks.background = null
            binding.btnSubTabTracks.setTextColor(secondary)
            binding.rvRankings.adapter = artistAdapter
        }
    }

    private fun setSortMode(mode: Int) {
        sortModeFlow.value = mode
        val isDuration = mode == SORT_DURATION
        trackAdapter.sortByDuration = isDuration
        artistAdapter.sortByDuration = isDuration
        wrappedAdapter.sortByDuration = isDuration
        trendsByPeriodKey = StatsDetailAndTrendsHelper.computeTrends(allWrappedItemsFlow.value, isDuration)
        wrappedAdapter.trendsByPeriodKey = trendsByPeriodKey
        wrappedAdapter.notifyDataSetChanged()
        updateSortPillText(mode)
    }

    private fun updateSortPillText(mode: Int) {
        val label = if (mode == SORT_PLAYS) AppLocale.tr("⇅ Plays", "⇅ Écoutes", "⇅ Прослушивания") else AppLocale.tr("⇅ Duration", "⇅ Durée", "⇅ Длительность")
        binding.btnToggleSortRankings.text = label
        binding.btnToggleSortWrapped.text = label
    }

    private fun setWrappedCategoryFilter(category: PeriodCategory?) {
        wrappedCategoryFilterFlow.value = category
        updateWrappedFilterChipsAppearance(category)
    }

    private fun updateWrappedFilterChipsAppearance(selected: PeriodCategory?) {
        val purple = ContextCompat.getColor(this, R.color.wrapped_purple)
        val surface = ContextCompat.getColor(this, R.color.bg_surface_elevated)
        val textPrimary = ContextCompat.getColor(this, R.color.text_primary)
        val textSecondary = ContextCompat.getColor(this, R.color.text_secondary)

        val chips = listOf(
            binding.chipWrappedAll to null,
            binding.chipWrappedSeasons to PeriodCategory.SEASON,
            binding.chipWrappedMonths to PeriodCategory.MONTH,
            binding.chipWrappedYears to PeriodCategory.YEAR
        )

        for ((chip, cat) in chips) {
            val active = cat == selected
            chip.backgroundTintList = ColorStateList.valueOf(if (active) purple else surface)
            chip.setTextColor(if (active) textPrimary else textSecondary)
        }
    }

    private fun showSettingsAndBackupDialog() {
        val dialog = BottomSheetDialog(this)
        val sheetBinding = DialogSettingsBackupBinding.inflate(LayoutInflater.from(this))
        dialog.setContentView(sheetBinding.root)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED

        updateSheetUnitSelection(sheetBinding, WrappedPeriodCalculator.useMinutesOnly)
        updateSheetTopLimitSelection(sheetBinding, quickTopLimit)
        updateSheetLanguageSelection(sheetBinding, AppLocale.getLanguage(this))

        sheetBinding.btnSheetLangEn.setOnClickListener {
            if (AppLocale.getLanguage(this) != AppLocale.LANG_EN) {
                AppLocale.setLanguage(this, AppLocale.LANG_EN)
                dialog.dismiss()
                recreate()
            }
        }
        sheetBinding.btnSheetLangFr.setOnClickListener {
            if (AppLocale.getLanguage(this) != AppLocale.LANG_FR) {
                AppLocale.setLanguage(this, AppLocale.LANG_FR)
                dialog.dismiss()
                recreate()
            }
        }
        sheetBinding.btnSheetLangRu.setOnClickListener {
            if (AppLocale.getLanguage(this) != AppLocale.LANG_RU) {
                AppLocale.setLanguage(this, AppLocale.LANG_RU)
                dialog.dismiss()
                recreate()
            }
        }
        sheetBinding.btnSheetUnitMinutes.setOnClickListener {
            setDurationUnit(true)
            updateSheetUnitSelection(sheetBinding, true)
        }

        sheetBinding.btnSheetUnitHours.setOnClickListener {
            setDurationUnit(false)
            updateSheetUnitSelection(sheetBinding, false)
        }

        sheetBinding.btnSheetTop3.setOnClickListener {
            setQuickTopLimit(3)
            updateSheetTopLimitSelection(sheetBinding, 3)
        }

        sheetBinding.btnSheetTop5.setOnClickListener {
            setQuickTopLimit(5)
            updateSheetTopLimitSelection(sheetBinding, 5)
        }

        sheetBinding.btnSheetTop10.setOnClickListener {
            setQuickTopLimit(10)
            updateSheetTopLimitSelection(sheetBinding, 10)
        }

        sheetBinding.tvSheetAutoBackupStatus.text = latestBackupStatusText

        sheetBinding.btnSheetRunAutoBackup.setOnClickListener {
            triggerWeeklyAutoBackup(force = true)
            dialog.dismiss()
        }

        sheetBinding.btnSheetExportJson.setOnClickListener {
            dialog.dismiss()
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
            exportDocumentLauncher.launch("aimp_wrapped_backup_$timestamp.json")
        }

        sheetBinding.btnSheetImportJson.setOnClickListener {
            dialog.dismiss()
            importDocumentLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
        }

        sheetBinding.btnSheetRescanArt.text = AppLocale.tr("Rescan now (${OnlineCoverFetcher.getLastSyncLabel(this)})", "Rescanner maintenant (${OnlineCoverFetcher.getLastSyncLabel(this)})", "Сканировать сейчас (${OnlineCoverFetcher.getLastSyncLabel(this)})")
        sheetBinding.btnSheetRescanArt.setOnClickListener {
            dialog.dismiss()
            if (!LocalAudioArtResolver.hasAudioPermission(this)) {
                ensureAudioPermissionAndScanCovers()
                Toast.makeText(
                    this,
                    AppLocale.tr(
                        "Please allow Music & Audio permission, then tap Rescan again.",
                        "Autorisez l'accès Musique et audio, puis relancez Rescan.",
                        "Разрешите доступ к музыке и аудио, затем нажмите Rescan снова."
                    ),
                    Toast.LENGTH_LONG
                ).show()
                return@setOnClickListener
            }
            com.example.aimpwrapped.ui.EnhancedCoverFinder.invalidateLocalCache()
            lifecycleScope.launch {
                val localAudioCount = withContext(Dispatchers.IO) {
                    com.example.aimpwrapped.ui.EnhancedCoverFinder.getIndexedAudioCount(this@MainActivity)
                }
                Toast.makeText(
                    this@MainActivity,
                    AppLocale.tr(
                        "Scanning $localAudioCount audio files...",
                        "Analyse de $localAudioCount fichiers audio...",
                        "Сканирование $localAudioCount аудиофайлов..."
                    ),
                    Toast.LENGTH_SHORT
                ).show()
                val added = OnlineCoverFetcher.runDailyAutoCoverSyncIfNeeded(
                    this@MainActivity,
                    trackDao,
                    force = true
                ).coerceAtLeast(0)
                val diag = OnlineCoverFetcher.lastSyncDiagnostic
                if (added == 0 && !diag.isNullOrBlank()) {
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setTitle(AppLocale.tr("Cover Sync Diagnostic", "Diagnostic des pochettes", "Диагностика обложек"))
                        .setMessage("Local audio files found: $localAudioCount\n$diag")
                        .setPositiveButton("OK", null)
                        .show()
                } else {
                    Toast.makeText(
                        this@MainActivity,
                        AppLocale.tr(
                            "Covers synced (+$added new found)!",
                            "Pochettes synchronisées (+$added nouvelle(s) trouvée(s)) !",
                            "Обложки синхронизированы (найдено новых: +$added)!"
                        ),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        activeSettingsSheetBinding = sheetBinding
        refreshBatteryProtectionUi(sheetBinding)
        refreshLocationProtectionUi(sheetBinding)
        sheetBinding.btnSheetLocationPerm.setOnClickListener {
            if (!LocationCaptureHelper.hasAnyLocationPermission(this)) {
                requestForegroundLocationPermission()
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                !LocationCaptureHelper.hasBackgroundLocationPermission(this)
            ) {
                promptBackgroundLocationPermission()
            } else {
                val next = !LocationCaptureHelper.isLocationTrackingEnabled(this)
                LocationCaptureHelper.setLocationTrackingEnabled(this, next)
                refreshLocationProtectionUi(sheetBinding)
            }
        }
        sheetBinding.btnSheetBatteryOptimize.setOnClickListener {
            BackgroundProtectionHelper.openBatteryOptimizationSettings(this)
        }
        dialog.setOnDismissListener {
            if (activeSettingsSheetBinding === sheetBinding) {
                activeSettingsSheetBinding = null
            }
        }

        sheetBinding.btnSheetNotifSettings.setOnClickListener {
            dialog.dismiss()
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        dialog.show()
    }

    private fun refreshBatteryProtectionUi(sheetBinding: DialogSettingsBackupBinding) {
        val (statusText, isProtected) = BackgroundProtectionHelper.getStatusSummary(this)
        sheetBinding.tvSheetBatteryStatus.text = statusText
        sheetBinding.btnSheetBatteryOptimize.text = if (
            BackgroundProtectionHelper.isBatteryOptimizationIgnored(this)
        ) {
            getString(R.string.btn_battery_settings)
        } else {
            getString(R.string.btn_battery_unrestrict)
        }
        val accentColor = ContextCompat.getColor(
            this,
            if (isProtected) R.color.wrapped_green else R.color.text_primary
        )
        sheetBinding.btnSheetBatteryOptimize.setTextColor(accentColor)
    }

    private fun updateSheetLanguageSelection(sheetBinding: DialogSettingsBackupBinding, currentLang: String) {
        val activeBg = android.content.res.ColorStateList.valueOf(ContextCompat.getColor(this, R.color.wrapped_green))
        val activeText = ContextCompat.getColor(this, R.color.bg_primary)
        val inactiveText = ContextCompat.getColor(this, R.color.text_secondary)

        val buttons = listOf(
            AppLocale.LANG_EN to sheetBinding.btnSheetLangEn,
            AppLocale.LANG_FR to sheetBinding.btnSheetLangFr,
            AppLocale.LANG_RU to sheetBinding.btnSheetLangRu
        )
        for ((langCode, btn) in buttons) {
            if (langCode == currentLang) {
                btn.setBackgroundResource(R.drawable.bg_pill_badge)
                btn.backgroundTintList = activeBg
                btn.setTextColor(activeText)
            } else {
                btn.background = null
                btn.backgroundTintList = null
                btn.setTextColor(inactiveText)
            }
        }
    }

    private fun updateSheetUnitSelection(sheetBinding: DialogSettingsBackupBinding, useMinutes: Boolean) {
        val green = ContextCompat.getColor(this, R.color.wrapped_green)
        val darkBg = ContextCompat.getColor(this, R.color.bg_primary)
        val secondary = ContextCompat.getColor(this, R.color.text_secondary)

        if (useMinutes) {
            sheetBinding.btnSheetUnitMinutes.setBackgroundResource(R.drawable.bg_pill_badge)
            sheetBinding.btnSheetUnitMinutes.backgroundTintList = ColorStateList.valueOf(green)
            sheetBinding.btnSheetUnitMinutes.setTextColor(darkBg)

            sheetBinding.btnSheetUnitHours.background = null
            sheetBinding.btnSheetUnitHours.setTextColor(secondary)
        } else {
            sheetBinding.btnSheetUnitHours.setBackgroundResource(R.drawable.bg_pill_badge)
            sheetBinding.btnSheetUnitHours.backgroundTintList = ColorStateList.valueOf(green)
            sheetBinding.btnSheetUnitHours.setTextColor(darkBg)

            sheetBinding.btnSheetUnitMinutes.background = null
            sheetBinding.btnSheetUnitMinutes.setTextColor(secondary)
        }
    }

    private fun updateSheetTopLimitSelection(sheetBinding: DialogSettingsBackupBinding, limit: Int) {
        val green = ContextCompat.getColor(this, R.color.wrapped_green)
        val darkBg = ContextCompat.getColor(this, R.color.bg_primary)
        val secondary = ContextCompat.getColor(this, R.color.text_secondary)

        val options = listOf(
            sheetBinding.btnSheetTop3 to 3,
            sheetBinding.btnSheetTop5 to 5,
            sheetBinding.btnSheetTop10 to 10
        )

        for ((view, value) in options) {
            if (value == limit) {
                view.setBackgroundResource(R.drawable.bg_pill_badge)
                view.backgroundTintList = ColorStateList.valueOf(green)
                view.setTextColor(darkBg)
            } else {
                view.background = null
                view.setTextColor(secondary)
            }
        }
    }

    private fun refreshWrappedArchive() {
        lifecycleScope.launch {
            val byDuration = sortModeFlow.value == SORT_DURATION
            val (items, trends) = withContext(Dispatchers.IO) {
                val earliest = trackDao.getEarliestPlayTimestamp()
                val ranges = WrappedPeriodCalculator.generateAllPeriodsSince(earliest)
                val built = ArrayList<WrappedPeriodItem>(ranges.size)
                for (range in ranges) {
                    val summary = trackDao.getSummaryForRange(
                        range.key,
                        range.label,
                        range.startMs,
                        range.endMs
                    )
                    if (summary.totalPlays > 0 || range.isOngoing) {
                        built.add(WrappedPeriodItem(range = range, summary = summary))
                    }
                }
                val computedTrends = StatsDetailAndTrendsHelper.computeTrends(built, byDuration)
                built to computedTrends
            }
            trendsByPeriodKey = trends
            wrappedAdapter.trendsByPeriodKey = trends
            allWrappedItemsFlow.value = items
        }
    }

    private fun triggerWeeklyAutoBackup(force: Boolean) {
        lifecycleScope.launch {
            val status = AutoBackupManager.runWeeklyBackupIfNeeded(this@MainActivity, trackDao, force)
            latestBackupStatusText = status.savedLocationMessage
            if (force && status.justCreatedNow) {
                Toast.makeText(
                    this@MainActivity,
                    AppLocale.tr("Backup saved in Downloads/AIMP Wrapped", "Sauvegarde enregistrée dans Téléchargements/AIMP Wrapped", "Резервная копия сохранена в Загрузки/AIMP Wrapped"),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun normalizeDayStart(timeMs: Long): Long {
        return java.util.Calendar.getInstance().apply {
            timeInMillis = timeMs
            set(java.util.Calendar.HOUR_OF_DAY, 0)
            set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    private fun nextDayStartMs(dayStartMs: Long): Long {
        return java.util.Calendar.getInstance().apply {
            timeInMillis = dayStartMs
            add(java.util.Calendar.DAY_OF_MONTH, 1)
        }.timeInMillis
    }

    private fun initDailyListeningCard() {
        selectedDailyStatsDayStartMs = normalizeDayStart(System.currentTimeMillis())
        binding.btnPrevDay.setOnClickListener { shiftSelectedDay(-1) }
        binding.btnNextDay.setOnClickListener { shiftSelectedDay(1) }
        binding.btnPickDayDate.setOnClickListener { openDailyDatePicker() }
        binding.btnToggleHomeMoreDetails.text = AppLocale.tr(
            "Show habits & recent history ▾",
            "Afficher les habitudes et l'historique ▾",
            "Показать привычки и историю ▾"
        )
        binding.btnToggleHomeMoreDetails.setOnClickListener {
            val expanded = !binding.layoutHomeMoreDetails.isVisible
            binding.layoutHomeMoreDetails.isVisible = expanded
            binding.btnToggleHomeMoreDetails.text = if (expanded) {
                AppLocale.tr(
                    "Hide habits & recent history ▴",
                    "Masquer les habitudes et l'historique ▴",
                    "Скрыть привычки и историю ▴"
                )
            } else {
                AppLocale.tr(
                    "Show habits & recent history ▾",
                    "Afficher les habitudes et l'historique ▾",
                    "Показать привычки и историю ▾"
                )
            }
        }
        binding.cardDailyListening.setOnClickListener {
            val summary = latestDailySummary
            if (summary != null && summary.totalPlays > 0) {
                showWrappedSummaryDialog(summary, isAutomatic = false, onDismiss = null)
            } else {
                Toast.makeText(
                    this,
                    AppLocale.tr("No plays recorded on this day.", "Aucune écoute enregistrée ce jour-là.", "За этот день прослушиваний не найдено."),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        refreshDailyListeningCard()
    }

    private fun shiftSelectedDay(deltaDays: Int) {
        val todayStart = normalizeDayStart(System.currentTimeMillis())
        val base = if (selectedDailyStatsDayStartMs > 0L) selectedDailyStatsDayStartMs else todayStart
        val cal = java.util.Calendar.getInstance().apply {
            timeInMillis = base
            add(java.util.Calendar.DAY_OF_MONTH, deltaDays)
        }
        val candidate = normalizeDayStart(cal.timeInMillis)
        selectedDailyStatsDayStartMs = if (candidate > todayStart) todayStart else candidate
        refreshDailyListeningCard()
    }

    private fun openDailyDatePicker() {
        val todayStart = normalizeDayStart(System.currentTimeMillis())
        val current = if (selectedDailyStatsDayStartMs > 0L) selectedDailyStatsDayStartMs else todayStart
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = current }
        val dialog = android.app.DatePickerDialog(
            this,
            { _, year, month, dayOfMonth ->
                val picked = java.util.Calendar.getInstance().apply {
                    set(year, month, dayOfMonth, 0, 0, 0)
                    set(java.util.Calendar.MILLISECOND, 0)
                }.timeInMillis
                selectedDailyStatsDayStartMs = if (picked > todayStart) todayStart else picked
                refreshDailyListeningCard()
            },
            cal.get(java.util.Calendar.YEAR),
            cal.get(java.util.Calendar.MONTH),
            cal.get(java.util.Calendar.DAY_OF_MONTH)
        )
        dialog.datePicker.maxDate = System.currentTimeMillis()
        dialog.show()
    }

    private fun refreshDailyListeningCard() {
        val todayStart = normalizeDayStart(System.currentTimeMillis())
        if (selectedDailyStatsDayStartMs <= 0L) {
            selectedDailyStatsDayStartMs = todayStart
        }
        val dayStart = selectedDailyStatsDayStartMs
        val dayEnd = nextDayStartMs(dayStart)
        val yesterdayStart = java.util.Calendar.getInstance().apply {
            timeInMillis = todayStart
            add(java.util.Calendar.DAY_OF_MONTH, -1)
        }.timeInMillis

        val isToday = dayStart == todayStart
        val isYesterday = dayStart == yesterdayStart
        val dateFormatted = SimpleDateFormat(
            AppLocale.tr("MMM d, yyyy", "dd/MM/yyyy", "dd.MM.yyyy"),
            AppLocale.locale()
        ).format(Date(dayStart))

        binding.tvDailyListeningTitle.text = when {
            isToday -> AppLocale.tr("Today's listening", "Écoute du jour", "Прослушано сегодня")
            isYesterday -> AppLocale.tr("Yesterday's listening", "Écoute d'hier", "Прослушано вчера")
            else -> AppLocale.tr("Daily listening", "Écoute du jour", "За день")
        }

        binding.btnPickDayDate.text = when {
            isToday -> AppLocale.tr("Today 📅", "Aujourd'hui 📅", "Сегодня 📅")
            isYesterday -> AppLocale.tr("Yesterday 📅", "Hier 📅", "Вчера 📅")
            else -> "$dateFormatted 📅"
        }

        binding.btnNextDay.isEnabled = !isToday
        binding.btnNextDay.alpha = if (isToday) 0.35f else 1.0f

        lifecycleScope.launch {
            val summary = withContext(Dispatchers.IO) {
                trackDao.getSummaryForRange(
                    periodKey = "DAY_$dayStart",
                    periodLabel = dateFormatted,
                    startMs = dayStart,
                    endMs = dayEnd
                )
            }
            if (selectedDailyStatsDayStartMs != dayStart) return@launch
            latestDailySummary = summary
            binding.tvDailyDuration.text = WrappedPeriodCalculator.formatDuration(summary.totalDurationMs)

            if (summary.totalPlays <= 0 && summary.totalDurationMs <= 0L) {
                binding.tvDailyPlaysAndTop.text = AppLocale.tr(
                    "No music played on this date",
                    "Aucune musique écoutée à cette date",
                    "В этот день музыка не включалась"
                )
            } else {
                val playsText = formatPlays(summary.totalPlays)
                val topTrack = summary.topTracks.firstOrNull()
                binding.tvDailyPlaysAndTop.text = if (topTrack != null) {
                    AppLocale.tr(
                        "$playsText • Top: ${topTrack.title}",
                        "$playsText • Top : ${topTrack.title}",
                        "$playsText • Топ: ${topTrack.title}"
                    )
                } else {
                    playsText
                }
            }
        }
    }

    private fun refreshHabitsCard() {
        lifecycleScope.launch {
            val habits = trackDao.getListeningHabits()
            latestHabits = habits
            if (!habits.hasData) {
                binding.tvHabitChronotype.text = AppLocale.tr("Time profile: waiting for plays", "Profil horaire : en attente d'écoutes", "Профиль по времени: ожидание прослушиваний")
                binding.tvHabitFavoriteDay.text = AppLocale.tr("Favorite day: —", "Jour préféré : —", "Любимый день: —")
            } else {
                binding.tvHabitChronotype.text = habits.chronotypeTitle
                binding.tvHabitFavoriteDay.text =
                    AppLocale.tr("Favorite day: ${habits.favoriteDayLabel} • Record: ${habits.bestSingleDayLabel}", "Jour préféré : ${habits.favoriteDayLabel} • Record : ${habits.bestSingleDayLabel}", "Любимый день: ${habits.favoriteDayLabel} • Рекорд: ${habits.bestSingleDayLabel}")
            }
        }
    }

    private fun showDetailedHabitsDialog() {
        val habits = latestHabits
        if (habits == null || !habits.hasData) {
            Toast.makeText(this, AppLocale.tr("Not enough listening data yet.", "Pas encore assez de données d'écoute.", "Пока недостаточно данных о прослушиваниях."), Toast.LENGTH_SHORT).show()
            return
        }

        val dialog = BottomSheetDialog(this)
        val sheetBinding = DialogListeningHabitsBinding.inflate(LayoutInflater.from(this))
        dialog.setContentView(sheetBinding.root)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED

        sheetBinding.tvDialogChronotypeTitle.text = habits.chronotypeTitle
        sheetBinding.tvDialogChronotypeSub.text = habits.chronotypeSubtitle
        sheetBinding.tvDialogBestDay.text = habits.bestSingleDayLabel

        val slotBars: List<Pair<ProgressBar, TextView>> = listOf(
            sheetBinding.pbSlot0 to sheetBinding.tvSlot0Val,
            sheetBinding.pbSlot1 to sheetBinding.tvSlot1Val,
            sheetBinding.pbSlot2 to sheetBinding.tvSlot2Val,
            sheetBinding.pbSlot3 to sheetBinding.tvSlot3Val
        )
        val maxSlot = (habits.slotDurationsMs.maxOrNull() ?: 1L).coerceAtLeast(1L)
        habits.slotDurationsMs.forEachIndexed { i, dur ->
            if (i < slotBars.size) {
                val (pb, tv) = slotBars[i]
                tv.text = WrappedPeriodCalculator.formatDuration(dur)
                val targetProgress = ((dur * 1000L) / maxSlot).toInt().coerceIn(0, 1000)
                ObjectAnimator.ofInt(pb, "progress", 0, targetProgress).apply {
                    duration = 650L
                    startDelay = i * 90L
                    interpolator = DecelerateInterpolator()
                    start()
                }
            }
        }

        val dayBars: List<Pair<View, TextView>> = listOf(
            sheetBinding.barDay0 to sheetBinding.tvDayLbl0,
            sheetBinding.barDay1 to sheetBinding.tvDayLbl1,
            sheetBinding.barDay2 to sheetBinding.tvDayLbl2,
            sheetBinding.barDay3 to sheetBinding.tvDayLbl3,
            sheetBinding.barDay4 to sheetBinding.tvDayLbl4,
            sheetBinding.barDay5 to sheetBinding.tvDayLbl5,
            sheetBinding.barDay6 to sheetBinding.tvDayLbl6
        )
        val maxDay = (habits.dayOfWeekDurationsMs.maxOrNull() ?: 1L).coerceAtLeast(1L)
        val bestDayIdx = habits.dayOfWeekDurationsMs.indices.maxByOrNull { habits.dayOfWeekDurationsMs[it] } ?: -1
        val density = resources.displayMetrics.density
        val minBarPx = (6f * density).toInt()
        val maxBarPx = (86f * density).toInt()

        val greenColor = ContextCompat.getColor(this, R.color.wrapped_green)
        val purpleColor = ContextCompat.getColor(this, R.color.wrapped_purple)

        habits.dayOfWeekDurationsMs.forEachIndexed { i, dur ->
            if (i < dayBars.size) {
                val (barView, lblView) = dayBars[i]
                val isBest = (i == bestDayIdx && dur > 0L)
                barView.backgroundTintList = ColorStateList.valueOf(if (isBest) greenColor else purpleColor)
                if (isBest) {
                    lblView.setTextColor(greenColor)
                }
                val targetHeight = if (dur <= 0L) {
                    minBarPx
                } else {
                    (minBarPx + ((dur.toDouble() / maxDay.toDouble()) * (maxBarPx - minBarPx)).toInt())
                }
                ValueAnimator.ofInt(minBarPx, targetHeight).apply {
                    duration = 600L
                    startDelay = 150L + (i * 55L)
                    interpolator = DecelerateInterpolator()
                    addUpdateListener { anim ->
                        val lp = barView.layoutParams
                        lp.height = anim.animatedValue as Int
                        barView.layoutParams = lp
                    }
                    start()
                }
            }
        }

        sheetBinding.btnCloseHabitsDialog.setOnClickListener {
            dialog.dismiss()
        }

        dialog.show()
    }

    private fun openSinceDatePicker() {
        val cal = Calendar.getInstance().apply {
            timeInMillis = sinceTimestampFlow.value.takeIf { it > 0L } ?: System.currentTimeMillis()
        }
        val dialog = DatePickerDialog(
            this,
            { _, year, month, dayOfMonth ->
                val chosen = Calendar.getInstance().apply {
                    set(year, month, dayOfMonth, 0, 0, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                updateSinceTimestamp(chosen.timeInMillis, persistExplicitChoice = true)
            },
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH),
            cal.get(Calendar.DAY_OF_MONTH)
        )
        dialog.setButton(DialogInterface.BUTTON_NEUTRAL, AppLocale.tr("All-time", "Tout l'historique", "За всё время")) { _, _ ->
            resetSinceDateToEarliest()
        }
        dialog.show()
    }

    private fun checkAutomaticPeriodSummaries() {
        lifecycleScope.launch {
            val now = System.currentTimeMillis()
            val cal = Calendar.getInstance().apply { timeInMillis = now }
            val isFirstOfMonth = cal.get(Calendar.DAY_OF_MONTH) == 1

            val candidates = listOf(
                WrappedPeriodCalculator.getPreviousCompletedYear(now),
                WrappedPeriodCalculator.getPreviousCompletedSeason(now),
                WrappedPeriodCalculator.getPreviousCompletedMonth(now)
            )

            val queue = ArrayList<PeriodWrappedSummary>()
            for (period in candidates) {
                val alreadyShown = prefs.getBoolean("shown_${period.key}", false)
                if (!alreadyShown) {
                    val summary = trackDao.getSummaryForRange(
                        period.key,
                        period.label,
                        period.startMs,
                        period.endMs
                    )
                    if (summary.totalPlays > 0 && (isFirstOfMonth || !period.key.startsWith("MONTH_"))) {
                        queue.add(summary)
                    } else if (summary.totalPlays == 0) {
                        prefs.edit().putBoolean("shown_${period.key}", true).apply()
                    }
                }
            }

            if (queue.isNotEmpty()) {
                showSummaryQueue(queue, 0)
            }
        }
    }

    private fun showSummaryQueue(summaries: List<PeriodWrappedSummary>, index: Int) {
        if (index >= summaries.size) return
        val current = summaries[index]
        prefs.edit().putBoolean("shown_${current.periodKey}", true).apply()
        showWrappedSummaryDialog(current, isAutomatic = true) {
            showSummaryQueue(summaries, index + 1)
        }
    }

    private fun showWrappedSummaryDialog(
        summary: PeriodWrappedSummary,
        isAutomatic: Boolean,
        onDismiss: (() -> Unit)?
    ) {
        val limit = quickTopLimit
        val byDuration = sortModeFlow.value == SORT_DURATION
        val trend = trendsByPeriodKey[summary.periodKey]
        val pRange = allWrappedItemsFlow.value.firstOrNull { it.summary.periodKey == summary.periodKey }?.range

        val orderedArtists = if (byDuration) {
            summary.topArtists.sortedWith(
                compareByDescending<ArtistStat> { it.totalDurationMs }.thenByDescending { it.totalPlays }
            ).take(limit)
        } else {
            summary.topArtists.take(limit)
        }

        val orderedTracks = if (byDuration) {
            summary.topTracks.sortedWith(
                compareByDescending<TrackEntity> { it.totalDurationMs }.thenByDescending { it.playCount }
            ).take(limit)
        } else {
            summary.topTracks.take(limit)
        }

        val dialog = BottomSheetDialog(this)
        val sheetBinding = DialogWrappedStoryBinding.inflate(LayoutInflater.from(this))
        dialog.setContentView(sheetBinding.root)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED

        sheetBinding.tvStoryBadge.text = if (isAutomatic) AppLocale.tr("AUTOMATIC SUMMARY", "BILAN AUTOMATIQUE", "АВТОМАТИЧЕСКИЙ ИТОГ") else AppLocale.tr("WRAPPED SUMMARY", "BILAN WRAPPED", "ИТОГИ WRAPPED")
        if (trend != null) {
            sheetBinding.tvStoryTrendBadge.isVisible = true
            sheetBinding.tvStoryTrendBadge.text = trend.badgeText
            val trendColorRes = when {
                trend.badgeText.startsWith("★") -> R.color.wrapped_gold
                trend.isPositive -> R.color.wrapped_green
                else -> R.color.text_secondary
            }
            sheetBinding.tvStoryTrendBadge.setTextColor(ContextCompat.getColor(this, trendColorRes))
        } else {
            sheetBinding.tvStoryTrendBadge.isVisible = false
        }

        sheetBinding.tvStoryTitle.text = summary.periodLabel
        sheetBinding.tvStoryDuration.text = WrappedPeriodCalculator.formatDuration(summary.totalDurationMs)
        sheetBinding.tvStoryPlays.text = summary.totalPlays.toString()
        sheetBinding.tvStoryTracks.text = summary.uniqueTracks.toString()

        if (summary.totalPlays == 0) {
            sheetBinding.tvStoryEmptyMessage.isVisible = true
            sheetBinding.layoutStoryContent.isVisible = false
            sheetBinding.btnStoryShare.isVisible = false
        } else {
            sheetBinding.tvStoryEmptyMessage.isVisible = false
            sheetBinding.layoutStoryContent.isVisible = true
            sheetBinding.btnStoryShare.isVisible = true

            val topTrack = orderedTracks.firstOrNull()
            if (topTrack != null) {
                sheetBinding.cardStoryTopTrack.isVisible = true
                sheetBinding.tvStoryTopTrackTitle.text = topTrack.title
                sheetBinding.tvStoryTopTrackArtist.text = topTrack.artist
                sheetBinding.tvStoryTopTrackMeta.text =
                    "${formatPlays(topTrack.playCount)} • ${WrappedPeriodCalculator.formatDuration(topTrack.totalDurationMs)}"
                AlbumArtStorage.bindTrackArt(sheetBinding.ivStoryTopTrackArt, topTrack.title, topTrack.artist)

                sheetBinding.cardStoryTopTrack.setOnClickListener {
                    dialog.dismiss()
                    showTrackDetailDialog(topTrack.title, topTrack.artist)
                }

                val topKey = TopTrackAudioPlayer.buildTrackKey(topTrack.title, topTrack.artist)
                val initialState = TopTrackAudioPlayer.playbackStateFlow.value
                sheetBinding.btnStoryPlayTopTrack.text =
                    if (initialState.activeTrackKey == topKey && initialState.isPlaying) AppLocale.tr("⏸ Pause", "⏸ Pause", "⏸ Пауза") else AppLocale.tr("▶ Play", "▶ Écouter", "▶ Слушать")

                sheetBinding.btnStoryPlayTopTrack.setOnClickListener {
                    toggleTrackAudioWithFeedback(topTrack.title, topTrack.artist)
                    val updated = TopTrackAudioPlayer.playbackStateFlow.value
                    sheetBinding.btnStoryPlayTopTrack.text =
                        if (updated.activeTrackKey == topKey && updated.isPlaying) AppLocale.tr("⏸ Pause", "⏸ Pause", "⏸ Пауза") else AppLocale.tr("▶ Play", "▶ Écouter", "▶ Слушать")
                }
            } else {
                sheetBinding.cardStoryTopTrack.isVisible = false
            }

            val artistRows = listOf(
                Triple(sheetBinding.rowStoryArtist1, sheetBinding.ivStoryArtist1Art, sheetBinding.tvStoryArtist1Name to sheetBinding.tvStoryArtist1Stat),
                Triple(sheetBinding.rowStoryArtist2, sheetBinding.ivStoryArtist2Art, sheetBinding.tvStoryArtist2Name to sheetBinding.tvStoryArtist2Stat),
                Triple(sheetBinding.rowStoryArtist3, sheetBinding.ivStoryArtist3Art, sheetBinding.tvStoryArtist3Name to sheetBinding.tvStoryArtist3Stat)
            )
            artistRows.forEachIndexed { idx, (row, img, texts) ->
                val artist = orderedArtists.getOrNull(idx)
                if (artist == null) {
                    row.isVisible = false
                } else {
                    row.isVisible = true
                    texts.first.text = artist.artist
                    val baseMetric = if (byDuration) {
                        WrappedPeriodCalculator.formatDuration(artist.totalDurationMs)
                    } else {
                        formatPlays(artist.totalPlays)
                    }
                    val delta = trend?.artistRankDeltas?.get(AppDatabase.sanitizeArtist(artist.artist).lowercase())
                    texts.second.text = if (!delta.isNullOrEmpty()) "$baseMetric  $delta" else baseMetric
                    AlbumArtStorage.bindArtistArt(img, artist.artist)
                    row.setOnClickListener {
                        dialog.dismiss()
                        showArtistDetailDialog(
                            artistName = artist.artist,
                            startMs = pRange?.startMs ?: 0L,
                            endMs = pRange?.endMs ?: Long.MAX_VALUE,
                            periodLabel = summary.periodLabel
                        )
                    }
                }
            }

            sheetBinding.containerExtraStoryArtists.removeAllViews()
            orderedArtists.drop(3).forEachIndexed { idx, artist ->
                val extraRow = ItemHomeArtistRowBinding.inflate(
                    LayoutInflater.from(this),
                    sheetBinding.containerExtraStoryArtists,
                    false
                )
                extraRow.tvArtistRowRank.text = "#${idx + 4}"
                extraRow.tvArtistRowName.text = artist.artist
                val baseMetric = if (byDuration) {
                    WrappedPeriodCalculator.formatDuration(artist.totalDurationMs)
                } else {
                    formatPlays(artist.totalPlays)
                }
                val delta = trend?.artistRankDeltas?.get(AppDatabase.sanitizeArtist(artist.artist).lowercase())
                extraRow.tvArtistRowCount.text = if (!delta.isNullOrEmpty()) "$baseMetric  $delta" else baseMetric
                AlbumArtStorage.bindArtistArt(extraRow.ivArtistRowArt, artist.artist)
                extraRow.root.setOnClickListener {
                    dialog.dismiss()
                    showArtistDetailDialog(
                        artistName = artist.artist,
                        startMs = pRange?.startMs ?: 0L,
                        endMs = pRange?.endMs ?: Long.MAX_VALUE,
                        periodLabel = summary.periodLabel
                    )
                }
                sheetBinding.containerExtraStoryArtists.addView(extraRow.root)
            }

            sheetBinding.containerStoryTopTracks.removeAllViews()
            orderedTracks.forEachIndexed { idx, track ->
                val rowBinding = ItemStoryTrackBinding.inflate(
                    LayoutInflater.from(this),
                    sheetBinding.containerStoryTopTracks,
                    false
                )
                rowBinding.tvStoryTrackRank.text = "#${idx + 1}"
                rowBinding.tvStoryTrackName.text = track.title
                rowBinding.tvStoryTrackArtist.text = track.artist
                val baseMetric = if (byDuration) {
                    WrappedPeriodCalculator.formatDuration(track.totalDurationMs)
                } else {
                    formatPlays(track.playCount)
                }
                val tKey = "${AppDatabase.sanitizeArtist(track.artist).lowercase()}|${track.title.trim().lowercase()}"
                val delta = trend?.trackRankDeltas?.get(tKey)
                rowBinding.tvStoryTrackMetric.text = if (!delta.isNullOrEmpty()) "$baseMetric  $delta" else baseMetric
                AlbumArtStorage.bindTrackArt(rowBinding.ivStoryTrackArt, track.title, track.artist)
                rowBinding.root.setOnClickListener {
                    toggleTrackAudioWithFeedback(track.title, track.artist)
                }
                rowBinding.root.setOnLongClickListener {
                    dialog.dismiss()
                    showTrackDetailDialog(track.title, track.artist)
                    true
                }
                sheetBinding.containerStoryTopTracks.addView(rowBinding.root)
            }

            sheetBinding.btnStoryShare.setOnClickListener {
                val shareBody = buildString {
                    append("AIMP Wrapped — ${summary.periodLabel}\n")
                    if (trend != null) {
                        append(AppLocale.tr("• Trend: ${trend.badgeText}\n", "• Tendance : ${trend.badgeText}\n", "• Тренд: ${trend.badgeText}\n"))
                    }
                    append(AppLocale.tr("• Listening time: ${WrappedPeriodCalculator.formatDuration(summary.totalDurationMs)}\n", "• Temps d'écoute : ${WrappedPeriodCalculator.formatDuration(summary.totalDurationMs)}\n", "• Время прослушивания: ${WrappedPeriodCalculator.formatDuration(summary.totalDurationMs)}\n"))
                    append(AppLocale.tr("• Plays: ${summary.totalPlays} (${summary.uniqueTracks} tracks)\n\n", "• Écoutes : ${summary.totalPlays} (${summary.uniqueTracks} titres)\n\n", "• Прослушивания: ${summary.totalPlays} (${summary.uniqueTracks} ${AppLocale.pluralRu(summary.uniqueTracks, "трек", "трека", "треков")})\n\n"))
                    append(AppLocale.tr("TOP ${orderedArtists.size} ARTISTS\n", "TOP ${orderedArtists.size} ARTISTES\n", "ТОП-${orderedArtists.size} ИСПОЛНИТЕЛЕЙ\n"))
                    orderedArtists.forEachIndexed { idx, artist ->
                        append("#${idx + 1} ${artist.artist} (${formatPlays(artist.totalPlays)})\n")
                    }
                    append(AppLocale.tr("\nTOP ${orderedTracks.size} TRACKS\n", "\nTOP ${orderedTracks.size} TITRES\n", "\nТОП-${orderedTracks.size} ТРЕКОВ\n"))
                    orderedTracks.forEachIndexed { idx, track ->
                        append("#${idx + 1} ${track.title} — ${track.artist} (${formatPlays(track.playCount)})\n")
                    }
                }.trim()

                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "AIMP Wrapped — ${summary.periodLabel}")
                    putExtra(Intent.EXTRA_TEXT, shareBody)
                }
                startActivity(Intent.createChooser(sendIntent, AppLocale.tr("Share this Wrapped summary", "Partager ce bilan Wrapped", "Поделиться итогами Wrapped")))
            }
        }

        sheetBinding.btnStoryClose.setOnClickListener {
            dialog.dismiss()
        }

        dialog.setOnDismissListener {
            onDismiss?.invoke()
        }

        dialog.show()
    }

    private fun updatePermissionBanner() {
        val enabledPackages = NotificationManagerCompat.getEnabledListenerPackages(this)
        val hasAccess = enabledPackages.contains(packageName)
        binding.cardPermissionBanner.isVisible = !hasAccess
    }

    private fun observeDatabase() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    trackDao.observeTotalPlays().collect { total ->
                        animateIntCounter(binding.tvTotalPlays, lastDisplayedTotalPlays, total)
                        lastDisplayedTotalPlays = total
                        refreshHabitsCard()
                        refreshWrappedArchive()
                        if (mainSectionFlow.value == SECTION_MAP) { reloadMapMemories(autoCenter = false) }
                    }
                }

                launch {
                    trackDao.observeUniqueTrackCount().collect { count ->
                        animateIntCounter(binding.tvUniqueTracks, lastDisplayedUniqueTracks, count)
                        lastDisplayedUniqueTracks = count
                    }
                }

                launch {
                    sinceTimestampFlow
                        .flatMapLatest { since -> trackDao.observeStatsSince(since) }
                        .collect { stats ->
                            latestSinceDurationMs = stats.totalDurationMs
                            binding.tvSinceDuration.text = WrappedPeriodCalculator.formatDuration(stats.totalDurationMs)
                            binding.tvSincePlaysCount.text = AppLocale.tr("${formatPlays(stats.playCount)} in period", "${formatPlays(stats.playCount)} sur la période", "${formatPlays(stats.playCount)} за период")
                            refreshDailyListeningCard()
                        }
                }

                launch {
                    combine(
                        trackDao.observeAllTracks(),
                        sortModeFlow,
                        AlbumArtStorage.artUpdatedFlow
                    ) { tracks, sortMode, _ ->
                        sortTracks(tracks, sortMode).firstOrNull() to sortMode
                    }.collect { (topTrack, sortMode) ->
                        renderHeroTopTrack(topTrack, sortMode == SORT_DURATION)
                    }
                }

                launch {
                    TopTrackAudioPlayer.playbackStateFlow.collect { state ->
                        val hasActiveTrack = state.activeTrackKey != null && state.title.isNotEmpty()
                        binding.cardMiniPlayer.isVisible = hasActiveTrack
                        if (hasActiveTrack) {
                            binding.tvMiniPlayerTitle.text = state.title
                            binding.tvMiniPlayerArtist.text = state.artist
                            binding.btnMiniPlayPause.text = if (state.isPlaying) "⏸" else "▶"
                            AlbumArtStorage.bindTrackArt(binding.ivMiniPlayerArt, state.title, state.artist)
                        }

                        val hero = currentHeroTopTrack
                        val heroKey = if (hero != null) TopTrackAudioPlayer.buildTrackKey(hero.title, hero.artist) else null
                        val isHeroActive = heroKey != null && state.activeTrackKey == heroKey

                        if (isHeroActive && state.isPlaying) {
                            binding.btnHeroPlayPause.text = AppLocale.tr("⏸ Pause", "⏸ Pause", "⏸ Пауза")
                            startEqualizerAnimation()
                        } else {
                            binding.btnHeroPlayPause.text = AppLocale.tr("▶ Play", "▶ Écouter", "▶ Слушать")
                            stopEqualizerAnimation()
                        }

                        if (isHeroActive && state.durationMs > 0) {
                            binding.layoutHeroSeekBar.isVisible = true
                            binding.seekHeroAudio.max = state.durationMs
                            if (!isUserSeekingHero) {
                                binding.seekHeroAudio.progress = state.currentPositionMs
                                binding.tvHeroAudioTime.text = formatShortTime(state.currentPositionMs)
                            }
                        } else {
                            binding.layoutHeroSeekBar.isVisible = false
                        }
                    }
                }

                launch {
                    combine(
                        trackDao.observeAllArtists(),
                        sortModeFlow,
                        AlbumArtStorage.artUpdatedFlow
                    ) { artists, sortMode, _ ->
                        sortArtists(artists, sortMode) to sortMode
                    }.collect { (sortedArtists, sortMode) ->
                        latestSortedArtists = sortedArtists
                        renderTopArtists(sortedArtists, sortMode == SORT_DURATION)
                    }
                }

                val historySinceFlow = sinceTimestampFlow.flatMapLatest { since ->
                    trackDao.observeHistorySince(since)
                }

                launch {
                    combine(
                        trackDao.observeAllTracks(),
                        trackDao.observeAllArtists(),
                        historySinceFlow,
                        sinceTimestampFlow
                    ) { allTracks, allArtists, historySince, sinceMs ->
                        buildFilteredRankings(allTracks, allArtists, historySince, sinceMs)
                    }.combine(
                        combine(searchQueryFlow, rankingsSubTabFlow, sortModeFlow) { q, tab, sort ->
                            Triple(q, tab, sort)
                        }
                    ) { (filteredTracksByDate, filteredArtistsByDate), (query, subTab, sortMode) ->
                        UiListState(
                            tracks = sortTracks(filterTracks(filteredTracksByDate, query), sortMode),
                            artists = sortArtists(filterArtists(filteredArtistsByDate, query), sortMode),
                            subTab = subTab,
                            hasQuery = query.isNotEmpty(),
                            hasAnyData = filteredTracksByDate.isNotEmpty()
                        )
                    }.collect { state ->
                        if (state.subTab == SUBTAB_TRACKS) {
                            trackAdapter.submitList(state.tracks)
                            updateRankingsEmptyState(state.tracks.isEmpty(), state.hasQuery, state.hasAnyData)
                        } else {
                            artistAdapter.submitList(state.artists)
                            updateRankingsEmptyState(state.artists.isEmpty(), state.hasQuery, state.hasAnyData)
                        }
                    }
                }

                launch {
                    combine(
                        allWrappedItemsFlow,
                        wrappedCategoryFilterFlow
                    ) { items, categoryFilter ->
                        if (categoryFilter == null) items else items.filter { it.range.category == categoryFilter }
                    }.collect { filteredItems ->
                        wrappedAdapter.submitList(filteredItems)
                        binding.tvWrappedEmpty.isVisible = filteredItems.isEmpty()
                    }
                }

                stabilizeRecyclerViews(binding.root)
                launch {
                    AlbumArtStorage.artUpdatedFlow.collect {
                        delay(150L)
                        trackAdapter.notifyDataSetChanged()
                        artistAdapter.notifyDataSetChanged()
                        wrappedAdapter.notifyDataSetChanged()
                        MusicMapPinRenderer.clearCache()
                        if (mainSectionFlow.value == SECTION_MAP) {
                            renderClustersOnMap(debounceMs = 60L)
                        }
                    }
                }
            }
        }
    }

    private fun buildFilteredRankings(
        allTracks: List<TrackEntity>,
        allArtists: List<ArtistStat>,
        historySince: List<PlayLogEntry>,
        sinceMs: Long
    ): Pair<List<TrackEntity>, List<ArtistStat>> {
        if (sinceMs <= earliestDayStartMs || earliestDayStartMs <= 0L) {
            return allTracks to allArtists
        }

        val templateByKey = HashMap<String, TrackEntity>(allTracks.size)
        for (t in allTracks) {
            val key = "${AppDatabase.sanitizeArtist(t.artist).lowercase()}|${t.title.trim().lowercase()}"
            templateByKey[key] = t
        }

        data class TrackAcc(
            val template: TrackEntity,
            var count: Int,
            var durationMs: Long,
            var lastTs: Long
        )

        val trackMap = LinkedHashMap<String, TrackAcc>()
        val artistTemplateByName = allArtists.associateBy { AppDatabase.sanitizeArtist(it.artist).lowercase() }
        data class ArtistAcc(
            val displayName: String,
            var count: Int,
            var durationMs: Long,
            val distinctTracks: HashSet<String>,
            var lastTs: Long
        )
        val artistMap = LinkedHashMap<String, ArtistAcc>()

        for (entry in historySince) {
            val cleanArtist = AppDatabase.sanitizeArtist(entry.artist)
            val artistKey = cleanArtist.lowercase()
            val trackKey = "$artistKey|${entry.title.trim().lowercase()}"
            val template = templateByKey[trackKey]
            val entryTs = entry.playedAt
            val entryDur = entry.durationMs
            val playInc = if (entry.isPlay == 1) 1 else 0

            if (template != null) {
                val acc = trackMap[trackKey]
                if (acc == null) {
                    trackMap[trackKey] = TrackAcc(template, playInc, entryDur, entryTs)
                } else {
                    acc.count += playInc
                    acc.durationMs += entryDur
                    if (entryTs > acc.lastTs) acc.lastTs = entryTs
                }
            }

            val aAcc = artistMap[artistKey]
            if (aAcc == null) {
                val display = artistTemplateByName[artistKey]?.artist ?: cleanArtist
                artistMap[artistKey] = ArtistAcc(
                    displayName = display,
                    count = playInc,
                    durationMs = entryDur,
                    distinctTracks = if (playInc > 0) hashSetOf(trackKey) else hashSetOf(),
                    lastTs = entryTs
                )
            } else {
                aAcc.count += playInc
                aAcc.durationMs += entryDur
                if (playInc > 0) aAcc.distinctTracks.add(trackKey)
                if (entryTs > aAcc.lastTs) aAcc.lastTs = entryTs
            }
        }

        val tracksOut = trackMap.values.filter { it.count > 0 }.map { acc ->
            acc.template.copy(
                playCount = acc.count,
                totalDurationMs = acc.durationMs,
                lastPlayedAt = acc.lastTs
            )
        }

        val artistsOut = artistMap.values.filter { it.count > 0 }.map { acc ->
            ArtistStat(
                artist = acc.displayName,
                totalPlays = acc.count,
                totalDurationMs = acc.durationMs,
                trackCount = acc.distinctTracks.size,
                lastPlayedAt = acc.lastTs
            )
        }

        return tracksOut to artistsOut
    }

    private fun renderHeroTopTrack(topTrack: TrackEntity?, byDuration: Boolean) {
        currentHeroTopTrack = topTrack
        if (topTrack == null) {
            binding.cardHeroTopTrack.isVisible = false
            return
        }
        binding.cardHeroTopTrack.isVisible = true
        binding.tvHeroBadge.text = if (byDuration) AppLocale.tr("TRACK #1 • DURATION", "MORCEAU #1 • DURÉE", "ТРЕК #1 • ДЛИТЕЛЬНОСТЬ") else AppLocale.tr("TRACK #1 • PLAYS", "MORCEAU #1 • ÉCOUTES", "ТРЕК #1 • ПРОСЛУШИВАНИЯ")
        binding.tvHeroTrackTitle.text = topTrack.title
        binding.tvHeroTrackArtist.text = topTrack.artist
        binding.tvHeroTrackStats.text =
            "${formatPlays(topTrack.playCount)} • ${WrappedPeriodCalculator.formatDuration(topTrack.totalDurationMs)}"
        AlbumArtStorage.bindTrackArt(binding.ivHeroTrackArt, topTrack.title, topTrack.artist)
    }

    private fun formatShortTime(ms: Int): String {
        val totalSec = (ms / 1000).coerceAtLeast(0)
        val min = totalSec / 60
        val sec = totalSec % 60
        return String.format(Locale.US, "%d:%02d", min, sec)
    }

    private fun sortTracks(tracks: List<TrackEntity>, sortMode: Int): List<TrackEntity> {
        return if (sortMode == SORT_DURATION) {
            tracks.sortedWith(
                compareByDescending<TrackEntity> { it.totalDurationMs }
                    .thenByDescending { it.playCount }
                    .thenByDescending { it.lastPlayedAt }
            )
        } else {
            tracks.sortedWith(
                compareByDescending<TrackEntity> { it.playCount }
                    .thenByDescending { it.totalDurationMs }
                    .thenByDescending { it.lastPlayedAt }
            )
        }
    }

    private fun sortArtists(artists: List<ArtistStat>, sortMode: Int): List<ArtistStat> {
        return if (sortMode == SORT_DURATION) {
            artists.sortedWith(
                compareByDescending<ArtistStat> { it.totalDurationMs }
                    .thenByDescending { it.totalPlays }
            )
        } else {
            artists.sortedWith(
                compareByDescending<ArtistStat> { it.totalPlays }
                    .thenByDescending { it.totalDurationMs }
            )
        }
    }

    private fun filterTracks(tracks: List<TrackEntity>, query: String): List<TrackEntity> {
        if (query.isEmpty()) return tracks
        return tracks.filter {
            it.title.contains(query, ignoreCase = true) ||
                it.artist.contains(query, ignoreCase = true)
        }
    }

    private fun filterArtists(artists: List<ArtistStat>, query: String): List<ArtistStat> {
        if (query.isEmpty()) return artists
        return artists.filter { it.artist.contains(query, ignoreCase = true) }
    }

    private fun updateRankingsEmptyState(isEmpty: Boolean, hasQuery: Boolean, hasAnyData: Boolean) {
        binding.tvRankingsEmpty.isVisible = isEmpty
        if (isEmpty) {
            binding.tvRankingsEmpty.text = when {
                hasQuery && hasAnyData -> AppLocale.tr("No results for this search.", "Aucun résultat pour cette recherche.", "По этому запросу ничего не найдено.")
                sinceTimestampFlow.value > earliestDayStartMs -> AppLocale.tr("No plays recorded since this date.", "Aucune écoute enregistrée depuis cette date.", "С этой даты прослушиваний не записано.")
                else -> AppLocale.tr("No plays recorded yet.", "Aucune écoute enregistrée pour le moment.", "Прослушиваний пока не записано.")
            }
        }
    }

    private fun renderTopArtists(artists: List<ArtistStat>, byDuration: Boolean) {
        binding.tvTopArtistsTitle.text = AppLocale.tr("Top $quickTopLimit Artists", "Top $quickTopLimit Artistes", "Топ-$quickTopLimit исполнителей")

        if (artists.isEmpty()) {
            binding.tvTopArtistsEmpty.isVisible = true
            binding.layoutTopArtistsContainer.isVisible = false
            return
        }

        binding.tvTopArtistsEmpty.isVisible = false
        binding.layoutTopArtistsContainer.isVisible = true

        val visibleArtists = artists.take(quickTopLimit)
        val top1 = visibleArtists.getOrNull(0)
        val top2 = visibleArtists.getOrNull(1)
        val top3 = visibleArtists.getOrNull(2)

        binding.rowTopArtist1.visibility = if (top1 != null) View.VISIBLE else View.GONE
        if (top1 != null) {
            binding.tvTopArtist1Name.text = top1.artist
            binding.tvTopArtist1Count.text = if (byDuration) {
                WrappedPeriodCalculator.formatDuration(top1.totalDurationMs)
            } else {
                formatPlays(top1.totalPlays)
            }
            AlbumArtStorage.bindArtistArt(binding.ivTopArtist1Art, top1.artist)
            binding.rowTopArtist1.setOnClickListener {
                showArtistDetailDialog(top1.artist)
            }
            binding.rowTopArtist1.setOnLongClickListener {
                promptPickCustomCover(title = null, artist = top1.artist)
                true
            }
        }

        binding.rowTopArtist2.visibility = if (top2 != null) View.VISIBLE else View.GONE
        if (top2 != null) {
            binding.tvTopArtist2Name.text = top2.artist
            binding.tvTopArtist2Count.text = if (byDuration) {
                WrappedPeriodCalculator.formatDuration(top2.totalDurationMs)
            } else {
                formatPlays(top2.totalPlays)
            }
            AlbumArtStorage.bindArtistArt(binding.ivTopArtist2Art, top2.artist)
            binding.rowTopArtist2.setOnClickListener {
                showArtistDetailDialog(top2.artist)
            }
            binding.rowTopArtist2.setOnLongClickListener {
                promptPickCustomCover(title = null, artist = top2.artist)
                true
            }
        }

        binding.rowTopArtist3.visibility = if (top3 != null) View.VISIBLE else View.GONE
        if (top3 != null) {
            binding.tvTopArtist3Name.text = top3.artist
            binding.tvTopArtist3Count.text = if (byDuration) {
                WrappedPeriodCalculator.formatDuration(top3.totalDurationMs)
            } else {
                formatPlays(top3.totalPlays)
            }
            AlbumArtStorage.bindArtistArt(binding.ivTopArtist3Art, top3.artist)
            binding.rowTopArtist3.setOnClickListener {
                showArtistDetailDialog(top3.artist)
            }
            binding.rowTopArtist3.setOnLongClickListener {
                promptPickCustomCover(title = null, artist = top3.artist)
                true
            }
        }

        binding.containerExtraTopArtists.removeAllViews()
        visibleArtists.drop(3).forEachIndexed { idx, artist ->
            val rowBinding = ItemHomeArtistRowBinding.inflate(
                LayoutInflater.from(this),
                binding.containerExtraTopArtists,
                false
            )
            rowBinding.tvArtistRowRank.text = "#${idx + 4}"
            rowBinding.tvArtistRowName.text = artist.artist
            rowBinding.tvArtistRowCount.text = if (byDuration) {
                WrappedPeriodCalculator.formatDuration(artist.totalDurationMs)
            } else {
                formatPlays(artist.totalPlays)
            }
            AlbumArtStorage.bindArtistArt(rowBinding.ivArtistRowArt, artist.artist)
            rowBinding.root.setOnClickListener {
                showArtistDetailDialog(artist.artist)
            }
            rowBinding.root.setOnLongClickListener {
                promptPickCustomCover(title = null, artist = artist.artist)
                true
            }
            binding.containerExtraTopArtists.addView(rowBinding.root)
        }
    }

    private fun formatPlays(count: Int): String {
        return if (AppLocale.isRussian()) "$count ${AppLocale.pluralRu(count, "прослушивание", "прослушивания", "прослушиваний")}" else if (count <= 1) AppLocale.tr("$count play", "$count écoute") else AppLocale.tr("$count plays", "$count écoutes")
    }

    private fun exportDatabaseToUri(uri: Uri) {
        lifecycleScope.launch {
            runCatching {
                val tracks = withContext(Dispatchers.IO) { trackDao.getAllTracksOnce() }
                val history = withContext(Dispatchers.IO) { trackDao.getAllHistoryOnce() }
                val json = JsonBackupManager.serialize(tracks, history)
                withContext(Dispatchers.IO) {
                    contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { writer ->
                        writer.write(json)
                    } ?: error(AppLocale.tr("Unable to open file for writing.", "Impossible d'ouvrir le fichier en écriture.", "Не удалось открыть файл для записи."))
                }
                tracks.size
            }.onSuccess { exportedCount ->
                Toast.makeText(
                    this@MainActivity,
                    AppLocale.tr("Export successful: $exportedCount track(s) saved.", "Export réussi : $exportedCount titre(s) sauvegardé(s).", "Экспорт завершён: сохранено треков — $exportedCount."),
                    Toast.LENGTH_LONG
                ).show()
            }.onFailure { error ->
                Toast.makeText(
                    this@MainActivity,
                    AppLocale.tr("Export failed: ${error.localizedMessage}", "Échec de l'export : ${error.localizedMessage}", "Ошибка экспорта: ${error.localizedMessage}"),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun promptImportMode(uri: Uri) {
        MaterialAlertDialogBuilder(this)
            .setTitle(AppLocale.tr("Import JSON backup", "Importer une sauvegarde JSON", "Импорт резервной копии JSON"))
            .setMessage(AppLocale.tr("Do you want to merge this backup with your current stats or replace the entire database?", "Voulez-vous fusionner cette sauvegarde avec vos statistiques actuelles ou remplacer toute la base ?", "Объединить эту резервную копию с текущей статистикой или полностью заменить базу данных?"))
            .setPositiveButton(AppLocale.tr("Merge", "Fusionner", "Объединить")) { _, _ ->
                importDatabaseFromUri(uri, replaceExisting = false)
            }
            .setNegativeButton(AppLocale.tr("Replace", "Remplacer", "Заменить")) { _, _ ->
                importDatabaseFromUri(uri, replaceExisting = true)
            }
            .setNeutralButton(AppLocale.tr("Cancel", "Annuler", "Отмена"), null)
            .show()
    }

    private fun importDatabaseFromUri(uri: Uri, replaceExisting: Boolean) {
        lifecycleScope.launch {
            runCatching {
                val rawJson = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                        ?: error(AppLocale.tr("Unable to read the selected file.", "Impossible de lire le fichier sélectionné.", "Не удалось прочитать выбранный файл."))
                }
                val parsed = JsonBackupManager.deserialize(rawJson)
                withContext(Dispatchers.IO) {
                    trackDao.importBackup(parsed.tracks, parsed.history, replaceExisting)
                }
            }.onSuccess { count ->
                initSinceDate()
                refreshWrappedArchive()
                Toast.makeText(
                    this@MainActivity,
                    AppLocale.tr("Import complete: $count entry(ies) imported.", "Import terminé : $count entrée(s) importée(s).", "Импорт завершён: импортировано записей — $count."),
                    Toast.LENGTH_LONG
                ).show()
            }.onFailure { error ->
                Toast.makeText(
                    this@MainActivity,
                    AppLocale.tr("Invalid JSON file: ${error.localizedMessage}", "Fichier JSON invalide : ${error.localizedMessage}", "Некорректный файл JSON: ${error.localizedMessage}"),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private data class UiListState(
        val tracks: List<TrackEntity>,
        val artists: List<ArtistStat>,
        val subTab: Int,
        val hasQuery: Boolean,
        val hasAnyData: Boolean
    )

    companion object {
        private const val SECTION_HOME = 0
        private const val SECTION_RANKINGS = 1
        private const val SECTION_WRAPPED = 2
        private const val SECTION_MAP = 3
        private const val SUBTAB_TRACKS = 0
        private const val SUBTAB_ARTISTS = 1
        private const val SORT_PLAYS = 0
        private const val SORT_DURATION = 1
        private const val KEY_SINCE_TIMESTAMP = "since_timestamp_ms"
        private const val KEY_DURATION_IN_MINUTES = "duration_in_minutes"
        private const val KEY_QUICK_TOP_LIMIT = "quick_top_limit"
    }

    private fun initOsmdroidConfiguration() {
        val baseDir = File(cacheDir, "osmdroid")
        val prefsOsm = getSharedPreferences("osmdroid_prefs", Context.MODE_PRIVATE)
        if (!prefsOsm.getBoolean("v3_headers_cache_purged", false)) {
            runCatching { baseDir.deleteRecursively() }
            runCatching { getExternalFilesDir(null)?.let { File(it, "osmdroid").deleteRecursively() } }
            prefsOsm.edit().putBoolean("v3_headers_cache_purged", true).apply()
        }
        Configuration.getInstance().apply {
            load(applicationContext, prefsOsm)
            userAgentValue = "AIMPWrapped/1.0 (Android; MusicMap)"
            additionalHttpRequestProperties["Referer"] = "https://aimpwrapped.app/"
            additionalHttpRequestProperties["X-Requested-With"] = "com.example.aimpwrapped"
            osmdroidBasePath = baseDir
            osmdroidTileCache = File(baseDir, "tiles")
        }
    }

    private fun setupMusicMap() {
        val darkSlateMatrix = ColorMatrix(
            floatArrayOf(
                 0.0f,  0.0f, -1.0f, 0.0f, 255f,
                 0.0f, -1.0f,  0.0f, 0.0f, 255f,
                -1.0f,  0.0f,  0.0f, 0.0f, 255f,
                 0.0f,  0.0f,  0.0f, 1.0f,   0f
            )
        )
        binding.osmMapView.apply {
            setTileSource(
                XYTileSource(
                    "OSM_Dark_v3",
                    1,
                    19,
                    256,
                    ".png",
                    arrayOf("https://tile.openstreetmap.org/")
                )
            )
            overlayManager.tilesOverlay.apply {
                setColorFilter(ColorMatrixColorFilter(darkSlateMatrix))
                loadingBackgroundColor = Color.parseColor("#12141C")
                loadingLineColor = Color.parseColor("#1F2330")
            }
            setMultiTouchControls(true)
            setTilesScaledToDpi(true)
            isHorizontalMapRepetitionEnabled = false
            isVerticalMapRepetitionEnabled = false
            minZoomLevel = 2.5
            maxZoomLevel = 19.0
            zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
            controller.setZoom(6.0)
            controller.setCenter(GeoPoint(48.8566, 2.3522))
            addMapListener(object : MapListener {
                override fun onScroll(event: ScrollEvent?): Boolean {
                    if (mainSectionFlow.value == SECTION_MAP && lastRenderedMapZoom < 0.0) {
                        renderClustersOnMap(debounceMs = 0L)
                    }
                    return false
                }

                override fun onZoom(event: ZoomEvent?): Boolean {
                    if (mainSectionFlow.value == SECTION_MAP) {
                        val currentZoom = zoomLevelDouble
                        if (lastRenderedMapZoom < 0.0 || abs(currentZoom - lastRenderedMapZoom) >= 0.35) {
                            renderClustersOnMap(debounceMs = 110L)
                        }
                    }
                    return false
                }
            })
        }

        binding.btnEnableMapLocation.setOnClickListener {
            requestForegroundLocationPermission()
        }

        binding.btnMapRecenter.setOnClickListener {
            if (!LocationCaptureHelper.hasAnyLocationPermission(this)) {
                requestForegroundLocationPermission()
            } else {
                centerMapOnBestAvailablePoint(animate = true)
            }
        }

        binding.btnMapFilterTrack.setOnClickListener {
            openMapTrackFilterDialog()
        }

        binding.btnMapClearFilter.setOnClickListener {
            mapFilterTrackKey = null
            binding.btnMapFilterTrack.text = getString(R.string.map_filter_all)
            binding.btnMapClearFilter.isVisible = false
            selectedMapCluster = null
            renderClustersOnMap(debounceMs = 0L)
        }

        binding.btnCloseMapCluster.setOnClickListener {
            selectedMapCluster = null
            updateMapBottomCard()
        }
    }

    private fun requestForegroundLocationPermission() {
        requestLocationPermissionsLauncher.launch(
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
        )
    }

    private fun promptBackgroundLocationPermission() {
        MaterialAlertDialogBuilder(this)
            .setTitle(AppLocale.tr("Background location", "Localisation en arrière-plan", "Геолокация в фоне"))
            .setMessage(
                AppLocale.tr(
                    "To pin your songs even when your phone is locked in your pocket, select \"Allow all the time\" in Location permissions.",
                    "Pour épingler vos musiques même lorsque le téléphone est verrouillé dans votre poche, choisissez « Toujours autoriser » dans les autorisations de localisation.",
                    "Чтобы отмечать треки даже при заблокированном экране, выберите «Разрешить в любом режиме» в настройках геолокации."
                )
            )
            .setPositiveButton(AppLocale.tr("Open settings", "Ouvrir les réglages", "Открыть настройки")) { _, _ ->
                val intent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            }
            .setNegativeButton(AppLocale.tr("Later", "Plus tard", "Позже"), null)
            .show()
    }

    private fun updateMapLocationBanner() {
        val hasPerm = LocationCaptureHelper.hasAnyLocationPermission(this)
        binding.cardMapLocationBanner.isVisible = !hasPerm
    }

    private fun refreshLocationProtectionUi(sheetBinding: DialogSettingsBackupBinding) {
        val hasPerm = LocationCaptureHelper.hasAnyLocationPermission(this)
        val hasBg = LocationCaptureHelper.hasBackgroundLocationPermission(this)
        val enabled = LocationCaptureHelper.isLocationTrackingEnabled(this)

        sheetBinding.tvSheetLocationStatus.text = when {
            !hasPerm -> AppLocale.tr(
                "• GPS: permission not granted",
                "• GPS : autorisation non accordée",
                "• GPS: разрешение не предоставлено"
            )
            !enabled -> AppLocale.tr(
                "• GPS: paused by user",
                "• GPS : désactivé manuellement",
                "• GPS: отключено пользователем"
            )
            hasBg -> AppLocale.tr(
                "• GPS: active (foreground & background)",
                "• GPS : actif (premier plan et arrière-plan)",
                "• GPS: активно (в приложении и в фоне)"
            )
            else -> AppLocale.tr(
                "• GPS: active while app is open (grant \"Allow all the time\" for screen-off tracking)",
                "• GPS : actif app ouverte (activez « Toujours autoriser » pour l'écran verrouillé)",
                "• GPS: активно при открытом приложении (включите «Разрешить всегда» для фона)"
            )
        }

        sheetBinding.btnSheetLocationPerm.text = when {
            !hasPerm -> getString(R.string.btn_enable)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !hasBg -> getString(R.string.btn_map_background_perm)
            enabled -> AppLocale.tr("Pause GPS tracking", "Mettre en pause le GPS", "Приостановить GPS")
            else -> AppLocale.tr("Resume GPS tracking", "Réactiver le GPS", "Возобновить GPS")
        }
    }

    private fun reloadMapMemories(autoCenter: Boolean) {
        lifecycleScope.launch {
            val entries = withContext(Dispatchers.IO) { trackDao.getGeolocatedHistoryOnce() }
            allGeolocatedEntries = entries
            if (autoCenter && entries.isNotEmpty()) {
                centerMapOnBestAvailablePoint(animate = false)
                mapHasCenteredInitially = true
            } else if (autoCenter) {
                centerMapOnBestAvailablePoint(animate = false)
            }
            renderClustersOnMap(debounceMs = 0L)
        }
    }

    private fun centerMapOnBestAvailablePoint(animate: Boolean) {
        val filtered = getFilteredMapEntries()
        if (filtered.size >= 2) {
            var minLat = 90.0
            var maxLat = -90.0
            var minLon = 180.0
            var maxLon = -180.0
            for (e in filtered) {
                val lat = e.latitude ?: continue
                val lon = e.longitude ?: continue
                if (lat < minLat) minLat = lat
                if (lat > maxLat) maxLat = lat
                if (lon < minLon) minLon = lon
                if (lon > maxLon) maxLon = lon
            }
            if (maxLat - minLat > 0.01 || maxLon - minLon > 0.01) {
                val box = BoundingBox(maxLat + 0.15, maxLon + 0.15, minLat - 0.15, minLon - 0.15)
                val mapView = binding.osmMapView
                if (mapView.width > 0 && mapView.height > 0) {
                    mapView.zoomToBoundingBox(box, animate)
                } else {
                    mapView.post {
                        if (mapView.width > 0 && mapView.height > 0) {
                            mapView.zoomToBoundingBox(box, false)
                        }
                    }
                }
                return
            }
        }

        val single = filtered.firstOrNull()
        if (single?.latitude != null && single.longitude != null) {
            val gp = GeoPoint(single.latitude, single.longitude)
            if (animate) {
                binding.osmMapView.controller.animateTo(gp, 13.0, 600L)
            } else {
                binding.osmMapView.controller.setZoom(13.0)
                binding.osmMapView.controller.setCenter(gp)
            }
            return
        }

        val lastLoc = LocationCaptureHelper.getQuickLastKnownLocation(this)
        if (lastLoc != null) {
            val gp = GeoPoint(lastLoc.latitude, lastLoc.longitude)
            if (animate) {
                binding.osmMapView.controller.animateTo(gp, 13.0, 600L)
            } else {
                binding.osmMapView.controller.setZoom(13.0)
                binding.osmMapView.controller.setCenter(gp)
            }
        }
    }

    private fun getFilteredMapEntries(): List<PlayLogEntry> {
        val key = mapFilterTrackKey ?: return allGeolocatedEntries
        return allGeolocatedEntries.filter {
            "${AppDatabase.sanitizeArtist(it.artist).lowercase()}|${it.title.trim().lowercase()}" == key
        }
    }

    private fun renderClustersOnMap(debounceMs: Long = 0L) {
        val entries = getFilteredMapEntries()
        updateMapBottomCard()

        mapRenderJob?.cancel()
        mapRenderJob = lifecycleScope.launch {
            if (debounceMs > 0L) {
                delay(debounceMs)
            }
            lastRenderedMapZoom = binding.osmMapView.zoomLevelDouble
            val radiusPx = 68f * resources.displayMetrics.density
            val clusters = MusicMapClusterer.clusterEntries(binding.osmMapView, entries, radiusPx)

            val preparedMarkers = ArrayList<Marker>(clusters.size)
            for (cluster in clusters) {
                val pinDrawable = MusicMapPinRenderer.getPinDrawable(
                    context = this@MainActivity,
                    title = cluster.topTrackTitle,
                    artist = cluster.topTrackArtist,
                    playCount = cluster.totalPlays
                )
                val marker = Marker(binding.osmMapView).apply {
                    position = cluster.center
                    setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                    icon = pinDrawable
                    title = cluster.placeLabel
                    setOnMarkerClickListener { _, _ ->
                        selectedMapCluster = cluster
                        binding.osmMapView.controller.animateTo(cluster.center)
                        updateMapBottomCard()
                        true
                    }
                }
                preparedMarkers.add(marker)
            }

            val tapCloseOverlay = MapEventsOverlay(object : MapEventsReceiver {
                override fun singleTapConfirmedHelper(p: GeoPoint?): Boolean {
                    if (selectedMapCluster != null) {
                        selectedMapCluster = null
                        updateMapBottomCard()
                        return true
                    }
                    return false
                }

                override fun longPressHelper(p: GeoPoint?): Boolean = false
            })

            binding.osmMapView.overlays.filterIsInstance<Marker>().forEach { it.onDetach(binding.osmMapView) }
            binding.osmMapView.overlays.clear()
            binding.osmMapView.overlays.add(tapCloseOverlay)
            binding.osmMapView.overlays.addAll(preparedMarkers)
            binding.osmMapView.invalidate()
        }
    }

    private fun updateMapBottomCard() {
        val cluster = selectedMapCluster
        if (cluster == null) {
            binding.btnCloseMapCluster.isVisible = false
            binding.scrollMapClusterTracks.isVisible = false
            binding.tvMapSheetTitle.text = getString(R.string.map_memories_title)
            val filtered = getFilteredMapEntries()
            if (filtered.isEmpty()) {
                binding.tvMapSheetSubtitle.text = getString(R.string.map_memories_subtitle)
            } else {
                val cities = filtered.mapNotNull { it.placeName?.trim()?.takeIf { p -> p.isNotEmpty() } }.toSet().size
                binding.tvMapSheetSubtitle.text = AppLocale.tr(
                    "${filtered.size} pinned play(s) across $cities place(s) — tap a cover pin!",
                    "${filtered.size} écoute(s) épinglée(s) dans $cities lieu(x) — touchez une pochette !",
                    "Отмечено прослушиваний: ${filtered.size} (мест: $cities) — нажмите на обложку!"
                )
            }
            return
        }

        binding.btnCloseMapCluster.isVisible = true
        binding.scrollMapClusterTracks.isVisible = true
        binding.tvMapSheetTitle.text = cluster.placeLabel
        binding.tvMapSheetSubtitle.text = AppLocale.tr(
            "${formatPlays(cluster.totalPlays)} • ${WrappedPeriodCalculator.formatDuration(cluster.totalDurationMs)}",
            "${formatPlays(cluster.totalPlays)} • ${WrappedPeriodCalculator.formatDuration(cluster.totalDurationMs)}",
            "${formatPlays(cluster.totalPlays)} • ${WrappedPeriodCalculator.formatDuration(cluster.totalDurationMs)}"
        )

        binding.containerMapClusterTracks.removeAllViews()
        val dateFmt = SimpleDateFormat(
            AppLocale.tr("MMM d, HH:mm", "dd/MM HH:mm", "dd.MM HH:mm"),
            AppLocale.locale()
        )
        cluster.tracks.forEachIndexed { idx, item ->
            val rowBinding = ItemStoryTrackBinding.inflate(
                LayoutInflater.from(this),
                binding.containerMapClusterTracks,
                false
            )
            rowBinding.tvStoryTrackRank.text = "#${idx + 1}"
            rowBinding.tvStoryTrackName.text = item.title
            rowBinding.tvStoryTrackArtist.text =
                "${AppLocale.displayArtist(item.artist)} • ${dateFmt.format(Date(item.lastPlayedAt))}"
            rowBinding.tvStoryTrackMetric.text = formatPlays(item.playCount)
            AlbumArtStorage.bindTrackArt(rowBinding.ivStoryTrackArt, item.title, item.artist)
            rowBinding.root.setOnClickListener {
                toggleTrackAudioWithFeedback(item.title, item.artist)
            }
            binding.containerMapClusterTracks.addView(rowBinding.root)
        }
    }

    private fun openMapTrackFilterDialog() {
        val distinctTracks = allGeolocatedEntries
            .groupBy { "${AppDatabase.sanitizeArtist(it.artist).lowercase()}|${it.title.trim().lowercase()}" }
            .map { (key, list) ->
                val sample = list.first()
                Triple(key, "${sample.title} — ${AppLocale.displayArtist(sample.artist)} (${list.size})", list.size)
            }
            .sortedByDescending { it.third }

        if (distinctTracks.isEmpty()) {
            Toast.makeText(
                this,
                AppLocale.tr("No geolocated plays yet.", "Aucune écoute géolocalisée pour le moment.", "Пока нет прослушиваний с геолокацией."),
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val labels = arrayOf(getString(R.string.map_filter_all)) + distinctTracks.map { it.second }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(AppLocale.tr("Filter map by track", "Filtrer la carte par morceau", "Фильтр карты по треку"))
            .setItems(labels) { _, which ->
                selectedMapCluster = null
                if (which == 0) {
                    mapFilterTrackKey = null
                    binding.btnMapFilterTrack.text = getString(R.string.map_filter_all)
                    binding.btnMapClearFilter.isVisible = false
                } else {
                    val chosen = distinctTracks[which - 1]
                    mapFilterTrackKey = chosen.first
                    binding.btnMapFilterTrack.text = chosen.second
                    binding.btnMapClearFilter.isVisible = true
                }
                centerMapOnBestAvailablePoint(animate = true)
                renderClustersOnMap(debounceMs = 0L)
            }
            .show()
    }

    private fun purgeZeroByteArtFiles() {
        runCatching {
            filesDir.walkTopDown().filter { it.isFile && it.length() < 256L && (it.name.endsWith(".jpg") || it.name.endsWith(".png") || it.name.endsWith(".webp")) }
                .forEach { it.delete() }
        }
    }
}
