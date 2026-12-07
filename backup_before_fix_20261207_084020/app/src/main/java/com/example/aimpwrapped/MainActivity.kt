package com.example.aimpwrapped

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
import com.example.aimpwrapped.ui.PeriodCategory
import com.example.aimpwrapped.ui.PeriodTrendInfo
import com.example.aimpwrapped.ui.StatsDetailAndTrendsHelper
import com.example.aimpwrapped.ui.TopTrackAudioPlayer
import com.example.aimpwrapped.ui.TrackAdapter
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
    private var latestBackupStatusText = "Vérification…"
    private var trendsByPeriodKey: Map<String, PeriodTrendInfo> = emptyMap()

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
            "Depuis le ${SimpleDateFormat("dd/MM/yyyy", Locale.FRENCH).format(Date(activeSince))}"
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
                    if (ok) "Pochette enregistrée !" else "Impossible de charger cette image.",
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        initDurationUnitPreference()
        initQuickTopLimitPreference()
        AlbumArtStorage.purgeLegacyPlaceholderCacheIfNeeded(this)
        purgeZeroByteArtFiles()
        applyEdgeToEdgeInsets()
        initSinceDate()
        setupUiControls()
        switchMainSection(SECTION_HOME)
        runHomeEntranceAnimation()
        observeDatabase()
        checkAutomaticPeriodSummaries()
        triggerWeeklyAutoBackup(force = false)
        lifecycleScope.launch { com.example.aimpwrapped.ui.OnlineCoverFetcher.runDailyAutoCoverSyncIfNeeded(this@MainActivity, trackDao, force = false) }
        ensureAudioPermissionAndScanCovers()
    }

    override fun onResume() {
        super.onResume()
        updatePermissionBanner()
        refreshHabitsCard()
        lifecycleScope.launch { com.example.aimpwrapped.ui.TrackDurationCorrector.recalibrateAllTracks(this@MainActivity, trackDao) }
        refreshWrappedArchive()
        lifecycleScope.launch { com.example.aimpwrapped.ui.OnlineCoverFetcher.runDailyAutoCoverSyncIfNeeded(this@MainActivity, trackDao, force = false) }
        if (LocalAudioArtResolver.hasAudioPermission(this)) {
            scanExistingLibraryCovers()
        }
    }

    override fun onPause() {
        super.onPause()
        TopTrackAudioPlayer.pause()
    }

    override fun onDestroy() {
        equalizerAnimatorSet?.cancel()
        TopTrackAudioPlayer.stop()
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
        binding.tvTopArtistsTitle.text = "Top $quickTopLimit Artistes"
    }

    private fun setQuickTopLimit(limit: Int) {
        val normalized = if (limit in listOf(3, 5, 10)) limit else 3
        quickTopLimit = normalized
        prefs.edit().putInt(KEY_QUICK_TOP_LIMIT, normalized).apply()
        binding.tvTopArtistsTitle.text = "Top $normalized Artistes"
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
        refreshHabitsCard()
        trackAdapter.notifyDataSetChanged()
        artistAdapter.notifyDataSetChanged()
        wrappedAdapter.notifyDataSetChanged()
    }

    private fun updateDurationUnitBadge(useMinutes: Boolean) {
        binding.btnToggleDurationUnit.text = if (useMinutes) "Minutes ⇄" else "Heures ⇄"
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
                "Autorisez l'accès à Musique et audio pour écouter le morceau.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val started = TopTrackAudioPlayer.toggleTrack(this, title, artist, startAtHook = true)
        if (!started) {
            Toast.makeText(
                this,
                "Fichier audio introuvable localement pour « $title ».",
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
            "Fiche détaillée du morceau",
            "Fiche détaillée de l'artiste",
            "Changer la pochette d'album"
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
            .setTitle("Pochette d'album")
            .setMessage("Choisir une image depuis votre galerie pour :\n$label")
            .setPositiveButton("Choisir une image") { _, _ ->
                pendingArtTargetTitle = title
                pendingArtTargetArtist = artist
                pickCustomArtLauncher.launch("image/*")
            }
            .setNegativeButton("Annuler", null)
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

                sheetBinding.tvDetailBadge.text = "FICHE ARTISTE"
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
                        "📅 Tout l'historique  •  Revenir à : $periodLabel ⇄"
                    } else {
                        "📅 $periodLabel  •  Voir tout l'historique ⇄"
                    }
                } else {
                    sheetBinding.tvDetailPeriodScope.isVisible = false
                }

                AlbumArtStorage.bindArtistArt(sheetBinding.ivDetailArt, detail.title)

                val topTrack = detail.rankedTracks.firstOrNull()
                if (topTrack != null) {
                    sheetBinding.btnDetailPlay.isVisible = true
                    sheetBinding.btnDetailPlay.text = "▶ Écouter #1"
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
                    sheetBinding.tvDetailTracksHeader.text = "MORCEAUX ÉCOUTÉS (${detail.rankedTracks.size})"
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

            sheetBinding.tvDetailBadge.text = "FICHE MORCEAU"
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
            sheetBinding.btnDetailPlay.text = "▶ Écouter"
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
            earliestDayStartMs = computeDayStartMs(earliest)
            val saved = prefs.getLong(KEY_SINCE_TIMESTAMP, -1L)
            if (saved > 0L) {
                updateSinceTimestamp(saved)
            } else {
                updateSinceTimestamp(earliestDayStartMs)
            }
        }
    }

    private fun resetSinceDateToEarliest() {
        lifecycleScope.launch {
            val earliest = withContext(Dispatchers.IO) { trackDao.getEarliestPlayTimestamp() }
            earliestDayStartMs = computeDayStartMs(earliest)
            updateSinceTimestamp(earliestDayStartMs)
        }
    }

    private fun updateSinceTimestamp(timestampMs: Long) {
        sinceTimestampFlow.value = timestampMs
        prefs.edit().putLong(KEY_SINCE_TIMESTAMP, timestampMs).apply()
        val formatted = SimpleDateFormat("dd/MM/yyyy", Locale.FRENCH).format(Date(timestampMs))
        binding.tvSinceDateBadge.text = "Depuis le $formatted"
        binding.btnRankingsSinceDate.text = "📅 Depuis le $formatted"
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

        binding.tvHeaderSubtitle.text = when (section) {
            SECTION_HOME -> "Vue d'ensemble"
            SECTION_RANKINGS -> "Vos titres & artistes"
            else -> "Vos bilans périodiques"
        }

        val green = ContextCompat.getColor(this, R.color.wrapped_green)
        val secondary = ContextCompat.getColor(this, R.color.text_secondary)
        val activeBg = ContextCompat.getColorStateList(this, R.color.bg_surface_elevated)

        val navItems = listOf(
            Triple(binding.navTabHome, binding.ivNavHome, binding.tvNavHome),
            Triple(binding.navTabRankings, binding.ivNavRankings, binding.tvNavRankings),
            Triple(binding.navTabWrapped, binding.ivNavWrapped, binding.tvNavWrapped)
        )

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
        val label = if (mode == SORT_PLAYS) "⇅ Écoutes" else "⇅ Durée"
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

        sheetBinding.btnSheetRescanArt.text = "Rescanner maintenant (${com.example.aimpwrapped.ui.OnlineCoverFetcher.getLastSyncLabel(this)})"
        sheetBinding.btnSheetRescanArt.setOnClickListener {
            dialog.dismiss()
            if (!LocalAudioArtResolver.hasAudioPermission(this)) {
                ensureAudioPermissionAndScanCovers()
            } else {
                lifecycleScope.launch {
                    val added = com.example.aimpwrapped.ui.OnlineCoverFetcher.runDailyAutoCoverSyncIfNeeded(
                        this@MainActivity,
                        trackDao,
                        force = true
                    ).coerceAtLeast(0)
                    Toast.makeText(
                        this@MainActivity,
                        "Pochettes synchronisées (+$added nouvelle(s) trouvée(s)) !",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        sheetBinding.btnSheetNotifSettings.setOnClickListener {
            dialog.dismiss()
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        dialog.show()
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
                    "Sauvegarde enregistrée dans Téléchargements/AIMP Wrapped",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun refreshHabitsCard() {
        lifecycleScope.launch {
            val habits = trackDao.getListeningHabits()
            latestHabits = habits
            if (!habits.hasData) {
                binding.tvHabitChronotype.text = "Profil horaire : en attente d'écoutes"
                binding.tvHabitFavoriteDay.text = "Jour préféré : —"
            } else {
                binding.tvHabitChronotype.text = habits.chronotypeTitle
                binding.tvHabitFavoriteDay.text =
                    "Jour préféré : ${habits.favoriteDayLabel} • Record : ${habits.bestSingleDayLabel}"
            }
        }
    }

    private fun showDetailedHabitsDialog() {
        val habits = latestHabits
        if (habits == null || !habits.hasData) {
            Toast.makeText(this, "Pas encore assez de données d'écoute.", Toast.LENGTH_SHORT).show()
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
                updateSinceTimestamp(chosen.timeInMillis)
            },
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH),
            cal.get(Calendar.DAY_OF_MONTH)
        )
        dialog.setButton(DialogInterface.BUTTON_NEUTRAL, "Tout l'historique") { _, _ ->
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

        sheetBinding.tvStoryBadge.text = if (isAutomatic) "BILAN AUTOMATIQUE" else "BILAN WRAPPED"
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
                    if (initialState.activeTrackKey == topKey && initialState.isPlaying) "⏸ Pause" else "▶ Écouter"

                sheetBinding.btnStoryPlayTopTrack.setOnClickListener {
                    toggleTrackAudioWithFeedback(topTrack.title, topTrack.artist)
                    val updated = TopTrackAudioPlayer.playbackStateFlow.value
                    sheetBinding.btnStoryPlayTopTrack.text =
                        if (updated.activeTrackKey == topKey && updated.isPlaying) "⏸ Pause" else "▶ Écouter"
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
                        val pRange = allWrappedItemsFlow.value.firstOrNull { it.summary.periodKey == summary.periodKey }?.range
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
                    showArtistDetailDialog(artist.artist)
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
                        append("• Tendance : ${trend.badgeText}\n")
                    }
                    append("• Temps d'écoute : ${WrappedPeriodCalculator.formatDuration(summary.totalDurationMs)}\n")
                    append("• Écoutes : ${summary.totalPlays} (${summary.uniqueTracks} titres)\n\n")
                    append("TOP ${orderedArtists.size} ARTISTES\n")
                    orderedArtists.forEachIndexed { idx, artist ->
                        append("#${idx + 1} ${artist.artist} (${formatPlays(artist.totalPlays)})\n")
                    }
                    append("\nTOP ${orderedTracks.size} TITRES\n")
                    orderedTracks.forEachIndexed { idx, track ->
                        append("#${idx + 1} ${track.title} — ${track.artist} (${formatPlays(track.playCount)})\n")
                    }
                }.trim()

                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "AIMP Wrapped — ${summary.periodLabel}")
                    putExtra(Intent.EXTRA_TEXT, shareBody)
                }
                startActivity(Intent.createChooser(sendIntent, "Partager ce bilan Wrapped"))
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
                            binding.tvSincePlaysCount.text = "${formatPlays(stats.playCount)} sur la période"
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
                            binding.btnHeroPlayPause.text = "⏸ Pause"
                            startEqualizerAnimation()
                        } else {
                            binding.btnHeroPlayPause.text = "▶ Écouter"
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

                launch {
                    AlbumArtStorage.artUpdatedFlow.collect {
                        trackAdapter.notifyDataSetChanged()
                        artistAdapter.notifyDataSetChanged()
                        wrappedAdapter.notifyDataSetChanged()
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

            if (template != null) {
                val acc = trackMap[trackKey]
                if (acc == null) {
                    trackMap[trackKey] = TrackAcc(template, 1, entryDur, entryTs)
                } else {
                    acc.count += 1
                    acc.durationMs += entryDur
                    if (entryTs > acc.lastTs) acc.lastTs = entryTs
                }
            }

            val aAcc = artistMap[artistKey]
            if (aAcc == null) {
                val display = artistTemplateByName[artistKey]?.artist ?: cleanArtist
                artistMap[artistKey] = ArtistAcc(
                    displayName = display,
                    count = 1,
                    durationMs = entryDur,
                    distinctTracks = hashSetOf(trackKey),
                    lastTs = entryTs
                )
            } else {
                aAcc.count += 1
                aAcc.durationMs += entryDur
                aAcc.distinctTracks.add(trackKey)
                if (entryTs > aAcc.lastTs) aAcc.lastTs = entryTs
            }
        }

        val tracksOut = trackMap.values.map { acc ->
            acc.template.copy(
                playCount = acc.count,
                totalDurationMs = acc.durationMs,
                lastPlayedAt = acc.lastTs
            )
        }

        val artistsOut = artistMap.values.map { acc ->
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
        binding.tvHeroBadge.text = if (byDuration) "MORCEAU #1 • DURÉE" else "MORCEAU #1 • ÉCOUTES"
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
                hasQuery && hasAnyData -> "Aucun résultat pour cette recherche."
                sinceTimestampFlow.value > earliestDayStartMs -> "Aucune écoute enregistrée depuis cette date."
                else -> "Aucune écoute enregistrée pour le moment."
            }
        }
    }

    private fun renderTopArtists(artists: List<ArtistStat>, byDuration: Boolean) {
        binding.tvTopArtistsTitle.text = "Top $quickTopLimit Artistes"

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
        return if (count <= 1) "$count écoute" else "$count écoutes"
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
                    } ?: error("Impossible d'ouvrir le fichier en écriture.")
                }
                tracks.size
            }.onSuccess { exportedCount ->
                Toast.makeText(
                    this@MainActivity,
                    "Export réussi : $exportedCount titre(s) sauvegardé(s).",
                    Toast.LENGTH_LONG
                ).show()
            }.onFailure { error ->
                Toast.makeText(
                    this@MainActivity,
                    "Échec de l'export : ${error.localizedMessage}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun promptImportMode(uri: Uri) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Importer une sauvegarde JSON")
            .setMessage("Voulez-vous fusionner cette sauvegarde avec vos statistiques actuelles ou remplacer toute la base ?")
            .setPositiveButton("Fusionner") { _, _ ->
                importDatabaseFromUri(uri, replaceExisting = false)
            }
            .setNegativeButton("Remplacer") { _, _ ->
                importDatabaseFromUri(uri, replaceExisting = true)
            }
            .setNeutralButton("Annuler", null)
            .show()
    }

    private fun importDatabaseFromUri(uri: Uri, replaceExisting: Boolean) {
        lifecycleScope.launch {
            runCatching {
                val rawJson = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                        ?: error("Impossible de lire le fichier sélectionné.")
                }
                val parsed = JsonBackupManager.deserialize(rawJson)
                withContext(Dispatchers.IO) {
                    trackDao.importBackup(parsed.tracks, parsed.history, replaceExisting)
                }
            }.onSuccess { count ->
                refreshWrappedArchive()
                Toast.makeText(
                    this@MainActivity,
                    "Import terminé : $count entrée(s) importée(s).",
                    Toast.LENGTH_LONG
                ).show()
            }.onFailure { error ->
                Toast.makeText(
                    this@MainActivity,
                    "Fichier JSON invalide : ${error.localizedMessage}",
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
        private const val SUBTAB_TRACKS = 0
        private const val SUBTAB_ARTISTS = 1
        private const val SORT_PLAYS = 0
        private const val SORT_DURATION = 1
        private const val KEY_SINCE_TIMESTAMP = "since_timestamp_ms"
        private const val KEY_DURATION_IN_MINUTES = "duration_in_minutes"
        private const val KEY_QUICK_TOP_LIMIT = "quick_top_limit"
    }

    private fun purgeZeroByteArtFiles() {
        runCatching {
            filesDir.walkTopDown().filter { it.isFile && it.length() < 256L && (it.name.endsWith(".jpg") || it.name.endsWith(".png") || it.name.endsWith(".webp")) }
                .forEach { it.delete() }
        }
    }
}