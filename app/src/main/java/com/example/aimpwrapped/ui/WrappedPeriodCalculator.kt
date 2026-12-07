package com.example.aimpwrapped.ui

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

enum class PeriodCategory {
    SEASON,
    MONTH,
    YEAR;

    val badgeLabel: String
        get() = when (this) {
            SEASON -> com.example.aimpwrapped.AppLocale.tr("SEASON", "SAISON", "СЕЗОН")
            MONTH -> com.example.aimpwrapped.AppLocale.tr("MONTH", "MOIS", "МЕСЯЦ")
            YEAR -> com.example.aimpwrapped.AppLocale.tr("YEAR", "ANNÉE", "ГОД")
        }
}

data class PeriodRange(
    val key: String,
    val label: String,
    val startMs: Long,
    val endMs: Long,
    val category: PeriodCategory = PeriodCategory.MONTH,
    val isOngoing: Boolean = false
)

object WrappedPeriodCalculator {

    enum class Season(val id: String, val displayName: String) {
        WINTER("HIVER", "Hiver"),
        SPRING("PRINTEMPS", "Printemps"),
        SUMMER("ETE", "Été"),
        AUTUMN("AUTOMNE", "Automne")
    }

    fun getPreviousCompletedMonth(nowMs: Long = System.currentTimeMillis()): PeriodRange {
        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        cal.set(Calendar.DAY_OF_MONTH, 1)
        setStartOfDay(cal)
        val endMs = cal.timeInMillis

        cal.add(Calendar.MONTH, -1)
        val startMs = cal.timeInMillis

        val monthName = SimpleDateFormat("MMMM yyyy", com.example.aimpwrapped.AppLocale.locale())
            .format(cal.time)
            .replaceFirstChar { it.titlecase(com.example.aimpwrapped.AppLocale.locale()) }
        val key = String.format(
            Locale.US,
            "MONTH_%04d_%02d",
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1
        )
        return PeriodRange(key, com.example.aimpwrapped.AppLocale.tr(monthName, "Mois de $monthName"), startMs, endMs, PeriodCategory.MONTH, isOngoing = false)
    }

    fun getCurrentMonth(nowMs: Long = System.currentTimeMillis()): PeriodRange {
        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        cal.set(Calendar.DAY_OF_MONTH, 1)
        setStartOfDay(cal)
        val startMs = cal.timeInMillis

        val monthName = SimpleDateFormat("MMMM yyyy", com.example.aimpwrapped.AppLocale.locale())
            .format(cal.time)
            .replaceFirstChar { it.titlecase(com.example.aimpwrapped.AppLocale.locale()) }
        val key = String.format(
            Locale.US,
            "MONTH_%04d_%02d",
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1
        )

        cal.add(Calendar.MONTH, 1)
        val endMs = cal.timeInMillis
        return PeriodRange(key, monthName, startMs, endMs, PeriodCategory.MONTH, isOngoing = true)
    }

    fun getPreviousCompletedYear(nowMs: Long = System.currentTimeMillis()): PeriodRange {
        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val prevYear = cal.get(Calendar.YEAR) - 1
        return getYearRange(prevYear, com.example.aimpwrapped.AppLocale.tr("Year $prevYear", "Année $prevYear", "$prevYear год"), isOngoing = false)
    }

    fun getCurrentYear(nowMs: Long = System.currentTimeMillis()): PeriodRange {
        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val year = cal.get(Calendar.YEAR)
        return getYearRange(year, com.example.aimpwrapped.AppLocale.tr("Year $year", "Année $year", "$year год"), isOngoing = true)
    }

    fun getYearRange(year: Int, label: String = com.example.aimpwrapped.AppLocale.tr("Year $year", "Année $year", "$year год"), isOngoing: Boolean = false): PeriodRange {
        val start = Calendar.getInstance().apply {
            set(year, Calendar.JANUARY, 1, 0, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val end = Calendar.getInstance().apply {
            set(year + 1, Calendar.JANUARY, 1, 0, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return PeriodRange("YEAR_$year", label, start.timeInMillis, end.timeInMillis, PeriodCategory.YEAR, isOngoing)
    }

    fun getPreviousCompletedSeason(nowMs: Long = System.currentTimeMillis()): PeriodRange {
        val (currentSeason, seasonYear) = getSeasonIdentifierForTime(nowMs)
        val (prevSeason, prevYear) = previousSeason(currentSeason, seasonYear)
        return getSeasonRange(prevSeason, prevYear, isOngoing = false)
    }

    fun getCurrentSeason(nowMs: Long = System.currentTimeMillis()): PeriodRange {
        val (currentSeason, seasonYear) = getSeasonIdentifierForTime(nowMs)
        return getSeasonRange(currentSeason, seasonYear, isOngoing = true)
    }

    fun getSeasonRange(season: Season, startYear: Int, isOngoing: Boolean = false): PeriodRange {
        val start = Calendar.getInstance()
        val end = Calendar.getInstance()
        val label: String

        when (season) {
            Season.SPRING -> {
                start.set(startYear, Calendar.MARCH, 20, 0, 0, 0)
                end.set(startYear, Calendar.JUNE, 21, 0, 0, 0)
                label = com.example.aimpwrapped.AppLocale.tr("Spring $startYear", "Printemps $startYear", "Весна $startYear")
            }
            Season.SUMMER -> {
                start.set(startYear, Calendar.JUNE, 21, 0, 0, 0)
                end.set(startYear, Calendar.SEPTEMBER, 22, 0, 0, 0)
                label = com.example.aimpwrapped.AppLocale.tr("Summer $startYear", "Été $startYear", "Лето $startYear")
            }
            Season.AUTUMN -> {
                start.set(startYear, Calendar.SEPTEMBER, 22, 0, 0, 0)
                end.set(startYear, Calendar.DECEMBER, 21, 0, 0, 0)
                label = com.example.aimpwrapped.AppLocale.tr("Autumn $startYear", "Automne $startYear", "Осень $startYear")
            }
            Season.WINTER -> {
                start.set(startYear, Calendar.DECEMBER, 21, 0, 0, 0)
                end.set(startYear + 1, Calendar.MARCH, 20, 0, 0, 0)
                label = com.example.aimpwrapped.AppLocale.tr("Winter $startYear/${startYear + 1}", "Hiver $startYear/${startYear + 1}", "Зима $startYear/${startYear + 1}")
            }
        }
        start.set(Calendar.MILLISECOND, 0)
        end.set(Calendar.MILLISECOND, 0)
        return PeriodRange(
            key = "SEASON_${season.id}_$startYear",
            label = label,
            startMs = start.timeInMillis,
            endMs = end.timeInMillis,
            category = PeriodCategory.SEASON,
            isOngoing = isOngoing
        )
    }

    fun generateAllPeriodsSince(
        earliestMs: Long?,
        nowMs: Long = System.currentTimeMillis()
    ): List<PeriodRange> {
        val effectiveEarliest = (earliestMs ?: nowMs).coerceAtMost(nowMs)
        val result = ArrayList<PeriodRange>()

        // 1. Saisons (de la saison en cours jusqu'à la première écoute)
        var (seasonCursor, seasonYearCursor) = getSeasonIdentifierForTime(nowMs)
        var isFirstSeason = true
        repeat(40) {
            val range = getSeasonRange(seasonCursor, seasonYearCursor, isOngoing = isFirstSeason)
            if (!isFirstSeason && range.endMs <= effectiveEarliest) {
                return@repeat
            }
            result.add(range)
            isFirstSeason = false
            val prev = previousSeason(seasonCursor, seasonYearCursor)
            seasonCursor = prev.first
            seasonYearCursor = prev.second
        }

        // 2. Mois (du mois en cours jusqu'au mois de la première écoute)
        val earliestMonthCal = Calendar.getInstance().apply {
            timeInMillis = effectiveEarliest
            set(Calendar.DAY_OF_MONTH, 1)
            setStartOfDay(this)
        }
        val monthCursor = Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(Calendar.DAY_OF_MONTH, 1)
            setStartOfDay(this)
        }
        var isFirstMonth = true
        repeat(120) {
            if (monthCursor.timeInMillis < earliestMonthCal.timeInMillis) return@repeat
            val startMs = monthCursor.timeInMillis
            val nextMonth = (monthCursor.clone() as Calendar).apply { add(Calendar.MONTH, 1) }
            val endMs = nextMonth.timeInMillis
            val monthName = SimpleDateFormat("MMMM yyyy", com.example.aimpwrapped.AppLocale.locale())
                .format(monthCursor.time)
                .replaceFirstChar { it.titlecase(com.example.aimpwrapped.AppLocale.locale()) }
            val key = String.format(
                Locale.US,
                "MONTH_%04d_%02d",
                monthCursor.get(Calendar.YEAR),
                monthCursor.get(Calendar.MONTH) + 1
            )
            result.add(
                PeriodRange(
                    key = key,
                    label = monthName,
                    startMs = startMs,
                    endMs = endMs,
                    category = PeriodCategory.MONTH,
                    isOngoing = isFirstMonth
                )
            )
            isFirstMonth = false
            monthCursor.add(Calendar.MONTH, -1)
        }

        // 3. Années (de l'année en cours jusqu'à l'année de la première écoute)
        val startYear = earliestMonthCal.get(Calendar.YEAR)
        val endYear = Calendar.getInstance().apply { timeInMillis = nowMs }.get(Calendar.YEAR)
        for (year in endYear downTo startYear) {
            result.add(getYearRange(year, com.example.aimpwrapped.AppLocale.tr("Year $year", "Année $year", "$year год"), isOngoing = (year == endYear)))
        }

        return result
    }

    private fun getSeasonIdentifierForTime(timeMs: Long): Pair<Season, Int> {
        val cal = Calendar.getInstance().apply { timeInMillis = timeMs }
        val year = cal.get(Calendar.YEAR)
        val month = cal.get(Calendar.MONTH)
        val day = cal.get(Calendar.DAY_OF_MONTH)
        val season = getSeasonForDate(month, day)
        val startYear = if (season == Season.WINTER && month < Calendar.MARCH) year - 1 else year
        return season to startYear
    }

    private fun previousSeason(season: Season, startYear: Int): Pair<Season, Int> {
        return when (season) {
            Season.WINTER -> Season.AUTUMN to startYear
            Season.AUTUMN -> Season.SUMMER to startYear
            Season.SUMMER -> Season.SPRING to startYear
            Season.SPRING -> Season.WINTER to (startYear - 1)
        }
    }

    private fun getSeasonForDate(month: Int, day: Int): Season {
        return when {
            (month == Calendar.DECEMBER && day >= 21) ||
                month == Calendar.JANUARY ||
                month == Calendar.FEBRUARY ||
                (month == Calendar.MARCH && day < 20) -> Season.WINTER
            (month == Calendar.MARCH && day >= 20) ||
                month == Calendar.APRIL ||
                month == Calendar.MAY ||
                (month == Calendar.JUNE && day < 21) -> Season.SPRING
            (month == Calendar.JUNE && day >= 21) ||
                month == Calendar.JULY ||
                month == Calendar.AUGUST ||
                (month == Calendar.SEPTEMBER && day < 22) -> Season.SUMMER
            else -> Season.AUTUMN
        }
    }

    private fun setStartOfDay(cal: Calendar) {
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
    }

    @Volatile
    var useMinutesOnly: Boolean = true

    fun formatDuration(durationMs: Long): String {
        val safeMs = durationMs.coerceAtLeast(0L)
        if (useMinutesOnly) {
            if (safeMs == 0L) return com.example.aimpwrapped.AppLocale.tr("0 min", "0 min", "0 мин")
            if (safeMs < 60_000L) return com.example.aimpwrapped.AppLocale.tr("${safeMs / 1000L} s", "${safeMs / 1000L} s", "${safeMs / 1000L} с")
            val totalMinutes = safeMs / 60_000L
            val formattedMin = String.format(com.example.aimpwrapped.AppLocale.locale(), "%,d", totalMinutes)
                .replace('\u00A0', ' ')
                .replace('\u202F', ' ')
            return com.example.aimpwrapped.AppLocale.tr("$formattedMin min", "$formattedMin min", "$formattedMin мин")
        }

        val totalSeconds = safeMs / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return when {
            hours > 0L && minutes > 0L -> com.example.aimpwrapped.AppLocale.tr("$hours h $minutes min", "$hours h $minutes min", "$hours ч $minutes мин")
            hours > 0L -> com.example.aimpwrapped.AppLocale.tr("$hours h", "$hours h", "$hours ч")
            minutes > 0L -> com.example.aimpwrapped.AppLocale.tr("$minutes min", "$minutes min", "$minutes мин")
            else -> com.example.aimpwrapped.AppLocale.tr("$seconds s", "$seconds s", "$seconds с")
        }
    }
}