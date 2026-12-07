package com.runningcoach.app

import com.runningcoach.data.AthleteDto
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.data.EventDto
import com.runningcoach.data.GoalBeforeLayoffRecord
import com.runningcoach.data.IntervalsJson
import com.runningcoach.data.PaceTargetDto
import com.runningcoach.data.SportSettingsDto
import com.runningcoach.data.StepDto
import com.runningcoach.data.WorkoutDocDto
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.DayAvailability
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.GoalBeforeLayoff
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.SpanKind
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.StepNode
import com.runningcoach.domain.Vdot
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.WorkoutEncoder
import com.runningcoach.domain.leaves
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DtoMappingTest {
    private val zones = Vdot.zones(40.0)

    private val written: List<StepNode> =
        listOf(
            LeafStep(StepLabels.WARM_UP, null, 2 * METERS_PER_MILE, DistanceUnit.MI, zones.e, StepIntensity.WARMUP),
            RepeatBlock(
                4,
                listOf(
                    LeafStep(StepLabels.T, null, 1000.0, DistanceUnit.KM, zones.t, StepIntensity.INTERVAL),
                    LeafStep(StepLabels.WALK_BACK, 90, null, null, zones.rest, StepIntensity.REST),
                ),
            ),
            LeafStep(StepLabels.EASY, 600, null, null, zones.e, StepIntensity.ACTIVE),
            LeafStep(StepLabels.COOL_DOWN, null, 1.5 * METERS_PER_MILE, DistanceUnit.MI, zones.e, StepIntensity.COOLDOWN),
        )

    // As intervals.icu parses a written step: the amount it was written with, a pace target, and no unit field.
    private fun dto(leaf: LeafStep) =
        StepDto(
            text = leaf.label,
            distance = leaf.distanceM,
            duration = leaf.durationSec?.toDouble(),
            intensity = leaf.intensity.wire,
            pace = leaf.pace?.let { PaceTargetDto(it.fastSecPerMi, it.slowSecPerMi, "secs/mi") },
        )

    private fun dto(node: StepNode): StepDto =
        when (node) {
            is LeafStep -> dto(node)
            is RepeatBlock -> StepDto(reps = node.reps, steps = node.steps.map(::dto))
        }

    @Test
    fun `read-back distance steps stay distances within 1 m and time steps durations within 1 s (AC 7, 19)`() {
        val mapped = assertNotNull(DtoMapping.doc(WorkoutDocDto(steps = written.map(::dto))))

        assertEquals(WorkoutEncoder.encode(written), WorkoutEncoder.encode(mapped.steps))
        val pairs = WorkoutDoc(written).leaves().zip(mapped.leaves())
        pairs.forEach { (original, read) ->
            assertEquals(original.distanceUnit, read.distanceUnit, "$read")
            val distance = original.distanceM
            if (distance != null) {
                assertTrue(abs(distance - checkNotNull(read.distanceM)) <= 1.0, "$read")
                assertNull(read.durationSec, "$read")
            } else {
                assertTrue(abs(checkNotNull(original.durationSec) - checkNotNull(read.durationSec)) <= 1, "$read")
                assertNull(read.distanceM, "$read")
            }
        }
    }

    @Test
    fun `a read-back step with both a distance and a duration keeps both amounts and no unit, so it never becomes a distance (AC 19)`() {
        val both = StepDto(StepLabels.EASY, distance = 2 * METERS_PER_MILE, duration = 1140.0, intensity = "active")

        val leaf = assertNotNull(DtoMapping.doc(WorkoutDocDto(steps = listOf(both)))).steps.single() as LeafStep

        assertNull(leaf.distanceUnit)
        assertEquals(2 * METERS_PER_MILE, leaf.distanceM)
        assertEquals(1140, leaf.durationSec)
        assertEquals("19m", WorkoutEncoder.amount(leaf))
    }

    @Test
    fun `batch B COR-2 a pace target reads back from secs per any distance, and one in units it cannot read is named`() {
        val secPerMi = 540.0
        val metres =
            mapOf(
                "secs/mi" to METERS_PER_MILE,
                "secs/km" to 1000.0,
                "secs/100m" to 100.0,
                "secs/400m" to 400.0,
                "secs/500m" to 500.0,
                "secs/100y" to 91.44,
                "secs/m" to 1.0,
            )
        for ((units, m) in metres) {
            val perUnit = secPerMi * m / METERS_PER_MILE
            val step = StepDto(StepLabels.EASY, distance = 1000.0, intensity = "active", pace = PaceTargetDto(perUnit, perUnit + 1, units))
            val leaf = assertNotNull(DtoMapping.doc(WorkoutDocDto(steps = listOf(step)))).steps.single() as LeafStep
            assertEquals(secPerMi, assertNotNull(leaf.pace, units).fastSecPerMi, 1e-6, units)
            assertNull(leaf.unreadPaceUnits, units)
        }
        val odd = StepDto(StepLabels.EASY, distance = 1000.0, intensity = "active", pace = PaceTargetDto(95.0, 100.0, "%pace"))
        val unread = assertNotNull(DtoMapping.doc(WorkoutDocDto(steps = listOf(odd)))).steps.single() as LeafStep
        assertNull(unread.pace)
        assertEquals("%pace", unread.unreadPaceUnits)
    }

    private fun coveredDays(endDateLocal: String?): List<LocalDate> {
        val event = DtoMapping.event(EventDto(7, "SICK", "2026-11-24T00:00:00", "Cold", endDateLocal = endDateLocal))
        return generateSequence(
            event.date.toJavaLocalDate(),
        ) { it.plusDays(1) }.takeWhile { it <= event.lastDate.toJavaLocalDate() }.toList()
    }

    @Test
    fun `an exclusive midnight end covers each day up to the day before it (AC 21)`() {
        val days = coveredDays("2026-11-28T00:00:00")

        assertEquals((24..27).map { LocalDate.of(2026, 11, it) }, days)
    }

    @Test
    fun `an exclusive end later in the day still covers that day`() {
        assertEquals((24..28).map { LocalDate.of(2026, 11, it) }, coveredDays("2026-11-28T18:00:00"))
    }

    @Test
    fun `a WORKOUT event carries the steps intervals icu parsed from its description, and none without a workout_doc`() {
        val json =
            """{"id":9,"category":"WORKOUT","start_date_local":"2026-12-10T00:00:00","name":"Easy run","type":"Run",""" +
                """"workout_doc":{"steps":[{"text":"Easy","distance":8000.0,"pace":{"start":330,"end":360,"units":"secs/km"}}]}}"""

        val event = DtoMapping.event(IntervalsJson.decodeFromString<EventDto>(json))
        val bare = DtoMapping.event(EventDto(10, "WORKOUT", "2026-12-11T00:00:00", "Tempo"))

        val step = event.doc?.leaves()?.single()
        assertEquals("Easy", step?.label)
        assertEquals(8000.0, step?.distanceM)
        assertNull(bare.doc)
    }

    @Test
    fun `a calendar event's single pace target reads as a band one percent either side of it, a plan workout's as before`() {
        val single = StepDto(text = "Easy", distance = 8000.0, pace = PaceTargetDto(value = 300.0, units = "secs/km"))
        val zone = StepDto(text = "Easy", distance = 8000.0, pace = PaceTargetDto(value = 2.0, units = "pace_zone"))
        val doc = WorkoutDocDto(steps = listOf(single, zone))

        val event = DtoMapping.doc(doc, singlePaces = true)!!.leaves()
        val workout = DtoMapping.doc(doc)!!.leaves()

        val perMi = 300.0 * METERS_PER_MILE / 1000
        assertEquals(perMi * 0.99, event[0].pace!!.fastSecPerMi, 1e-9)
        assertEquals(perMi * 1.01, event[0].pace!!.slowSecPerMi, 1e-9)
        assertEquals(perMi, event[0].statedPace!!, 1e-9)
        assertNull(event[1].pace)
        assertEquals("pace_zone", event[1].unreadPaceUnits)
        // A plan's folder workout reads a single value as no pace target, silently, as before (RR-3).
        assertEquals(listOf(null, null), workout.map { it.pace })
        assertEquals(listOf(null, null), workout.map { it.unreadPaceUnits })
    }

    @Test
    fun `an event carries its description as the span note`() {
        val event =
            DtoMapping.event(
                EventDto(8, "HOLIDAY", "2026-12-21T00:00:00", "Lisbon", endDateLocal = "2027-01-02T00:00:00", description = "No running"),
            )

        val span = EventSpans.spans(listOf(event)).single()

        assertEquals(LocalDate.of(2027, 1, 1), span.last.toJavaLocalDate())
        assertEquals("No running", span.note)
    }

    @Test
    fun `a missing end, an end on the start or an end before it covers only the start (AC 22, 23)`() {
        for (end in listOf(null, "2026-11-24T00:00:00", "2026-11-20T00:00:00")) {
            assertEquals(listOf(LocalDate.of(2026, 11, 24)), coveredDays(end), "end $end")
        }
    }

    @Test
    fun `the Run sport settings are the first record covering Run, whatever comes before it, and its pace is in sec per mi`() {
        val records =
            listOf(
                SportSettingsDto(1, listOf("Ride", "VirtualRide"), 9.5),
                SportSettingsDto(2, listOf("TrailRun", "Run"), 2.5),
                SportSettingsDto(3, listOf("Run"), 3.0),
            )
        val athlete = AthleteDto("i900041", sportSettings = records)

        assertEquals(2L, DtoMapping.runSportSettings(records)?.id)
        assertEquals(2L, DtoMapping.runSportSettings(athlete)?.id)
        assertEquals(METERS_PER_MILE / 2.5, assertNotNull(DtoMapping.thresholdPaceSecPerMi(athlete)), 1e-9)
        assertNull(DtoMapping.runSportSettings(records.take(1)))
        assertNull(DtoMapping.thresholdPaceSecPerMi(AthleteDto("i900041", sportSettings = records.take(1))))
        assertNull(DtoMapping.thresholdPaceSecPerMi(SportSettingsDto(2, listOf("Run"), 0.0)))
    }

    @Test
    fun `the threshold heart-rate floor is one above the top of the zone below the first zone named for threshold`() {
        val json =
            """{"id":2,"types":["Run"],"hr_zones":[140,152,160,170,176,182,195],""" +
                """"hr_zone_names":["Recovery","Aerobic","Tempo","SubThreshold","SuperThreshold","Aerobic Capacity","Anaerobic"]}"""
        val record = IntervalsJson.decodeFromString(SportSettingsDto.serializer(), json)

        assertEquals(161.0, DtoMapping.thresholdHrFloor(record))
        assertNull(DtoMapping.thresholdHrFloor(record.copy(hrZoneNames = null)))
        assertNull(DtoMapping.thresholdHrFloor(record.copy(hrZones = null)))
        assertNull(DtoMapping.thresholdHrFloor(record.copy(hrZoneNames = listOf("Z1", "Z2", "Z3", "Z4", "Z5", "Z6", "Z7"))))
        assertNull(DtoMapping.thresholdHrFloor(record.copy(hrZoneNames = listOf("Threshold", "Above"))))
    }

    @Test
    fun `the goal before a layoff keeps the layoff's last day, and a record without one stands for its first day`() {
        val moved = GoalBeforeLayoff(LocalDate.of(2027, 3, 4).toKotlinLocalDate(), 3120, LocalDate.of(2027, 3, 13).toKotlinLocalDate())

        assertEquals(GoalBeforeLayoffRecord("2027-03-04", 3120, "2027-03-13"), DtoMapping.goalBeforeLayoffRecord(moved))
        assertEquals(moved, DtoMapping.goalBeforeLayoff(DtoMapping.goalBeforeLayoffRecord(moved)))
        val legacy = DtoMapping.goalBeforeLayoff(GoalBeforeLayoffRecord("2027-03-04", 3120))
        assertEquals(LocalDate.of(2027, 3, 4).toKotlinLocalDate(), legacy.layoffLast)
        assertTrue(legacy.overlaps(LocalDate.of(2027, 3, 1).toKotlinLocalDate(), LocalDate.of(2027, 3, 4).toKotlinLocalDate()))
        assertTrue(!legacy.overlaps(LocalDate.of(2027, 3, 5).toKotlinLocalDate(), LocalDate.of(2027, 3, 20).toKotlinLocalDate()))
    }

    private fun events(json: String) = IntervalsJson.decodeFromString<List<EventDto>>(json).map(DtoMapping::event)

    @Test
    fun `an event's training availability, cap and sports map onto the event and its span (AC 8)`() {
        val event =
            events(
                """
                [{"id":9,"category":"INJURED","start_date_local":"2027-03-01T00:00:00","end_date_local":"2027-03-05T00:00:00",
                  "name":"Calf","training_availability":"LIMITED","max_training_time":2700,"can_train_sports":["Run","Ride"],
                  "type":"Run","distance":5000.0,"distance_target":10000.0}]
                """.trimIndent(),
            ).single()

        assertEquals("LIMITED", event.trainingAvailability)
        assertEquals(2700, event.maxTrainingTimeSec)
        assertEquals(listOf("Run", "Ride"), event.canTrainSports)
        assertEquals("Run", event.type)
        assertEquals(5000.0, event.distanceM)
        assertEquals(10000.0, event.distanceTargetM)
        val span = EventSpans.spans(listOf(event)).single()
        assertEquals(Availability.LIMITED, span.availability)
        assertEquals(2700, span.capSec)
        assertEquals(listOf("Run", "Ride"), span.canTrainSports)
        assertEquals(LocalDate.of(2027, 3, 4), span.last.toJavaLocalDate())
    }

    @Test
    fun `a SICK, INJURED or HOLIDAY event without availability, or with an unknown one, is UNAVAILABLE (AC 9)`() {
        val spans =
            EventSpans.spans(
                events(
                    """
                    [{"id":1,"category":"HOLIDAY","start_date_local":"2027-03-01T00:00:00"},
                     {"id":2,"category":"SICK","start_date_local":"2027-03-01T00:00:00","training_availability":"MAYBE"},
                     {"id":3,"category":"INJURED","start_date_local":"2027-03-01T00:00:00","training_availability":"NORMAL"}]
                    """.trimIndent(),
                ),
            )

        assertEquals(
            listOf(Availability.UNAVAILABLE, Availability.UNAVAILABLE, Availability.NORMAL),
            spans.map { it.availability },
        )
        assertTrue(spans.all { it.capSec == null && it.canTrainSports == null })
    }

    @Test
    fun `no intervals icu event category maps to an away span`() {
        val away = events("""[{"id":1,"category":"AWAY","start_date_local":"2027-03-01T00:00:00"}]""")

        assertEquals(emptyList(), EventSpans.spans(away))
    }

    private fun athlete(availability: String) = IntervalsJson.decodeFromString<AthleteDto>("""{"id":"i900041"$availability}""")

    /** [athlete]'s weekday availability with nothing to log; a log line fails the test. */
    private fun weekdays(athlete: AthleteDto) = DtoMapping.weekdayAvailability(athlete) { error("unexpected log: $it") }

    @Test
    fun `the athlete's weekday availability maps listed days and leaves the rest NORMAL (AC 10)`() {
        // ISO day numbers: 2 is Tuesday, 4 is Thursday, 5 is Friday.
        val athlete =
            athlete(
                ""","training_availability":[{"day_of_week":2,"training_availability":"UNAVAILABLE","max_training_time":600},
                    {"day_of_week":4,"training_availability":"LIMITED","max_training_time":2700},
                    {"day_of_week":5,"training_availability":"LIMITED","max_training_time":1800,"can_train_sports":["Ride"]}]""",
            )

        val weekdays = weekdays(athlete)

        assertEquals(DayOfWeek.entries.toSet(), weekdays.keys)
        // A cap belongs only to a LIMITED day.
        assertEquals(DayAvailability(Availability.UNAVAILABLE), weekdays[DayOfWeek.TUESDAY])
        assertEquals(DayAvailability(Availability.LIMITED, capSec = 45 * 60), weekdays[DayOfWeek.THURSDAY])
        // A LIMITED weekday with no running sport is unavailable, as on a span (AC 12).
        assertEquals(DayAvailability(Availability.UNAVAILABLE), weekdays[DayOfWeek.FRIDAY])
        val others = DayOfWeek.entries - setOf(DayOfWeek.TUESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY)
        assertTrue(others.all { weekdays[it] == DayAvailability.NORMAL }, "$weekdays")
    }

    @Test
    fun `a missing, null or empty weekday availability list leaves every weekday NORMAL (AC 10)`() {
        val allNormal = DayOfWeek.entries.associateWith { DayAvailability.NORMAL }

        assertEquals(allNormal, weekdays(athlete("")))
        assertEquals(allNormal, weekdays(athlete(""","training_availability":null""")))
        assertEquals(allNormal, weekdays(athlete(""","training_availability":[]""")))
    }

    @Test
    fun `explicit nulls in the athlete's and an event's availability fields decode as missing`() {
        val athlete =
            athlete(
                ""","name":null,"training_availability":[{"day_of_week":3,"training_availability":null,"max_training_time":null,
                    "can_train_sports":null}]""",
            )
        val event =
            events(
                """[{"id":1,"category":"SICK","start_date_local":"2027-03-01T00:00:00","training_availability":null,
                    "max_training_time":null,"can_train_sports":null,"type":null,"distance":null,"distance_target":null}]""",
            ).single()

        // A listed day without an availability is UNAVAILABLE, as an event without one is (AC 9).
        assertEquals(DayAvailability(Availability.UNAVAILABLE), weekdays(athlete)[DayOfWeek.WEDNESDAY])
        assertEquals(
            CalendarSpan(1, SpanKind.SICK, LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 1), "", null),
            EventSpans.spans(listOf(event)).single(),
        )
    }

    @Test
    fun `day_of_week 0 is Sunday as well as 7, and any other day is ignored with one log line`() {
        val logged = mutableListOf<String>()
        val athlete =
            athlete(
                ""","training_availability":[{"day_of_week":0,"training_availability":"UNAVAILABLE"},
                    {"day_of_week":8,"training_availability":"UNAVAILABLE"},{"day_of_week":-1,"training_availability":"LIMITED"},
                    {"training_availability":"UNAVAILABLE"}]""",
            )

        val weekdays = DtoMapping.weekdayAvailability(athlete, logged::add)

        assertEquals(DayAvailability(Availability.UNAVAILABLE), weekdays[DayOfWeek.SUNDAY])
        assertTrue((DayOfWeek.entries - DayOfWeek.SUNDAY).all { weekdays[it] == DayAvailability.NORMAL }, "$weekdays")
        assertEquals(1, logged.size, "$logged")
        assertTrue(listOf("8", "-1", "null").all { it in logged.single() }, logged.single())
        assertEquals(
            DayAvailability(Availability.LIMITED, 1800),
            weekdays(athlete(""","training_availability":[{"day_of_week":7,"training_availability":"LIMITED","max_training_time":1800}]"""))
                .getValue(DayOfWeek.SUNDAY),
        )
    }

    @Test
    fun `away periods become AWAY spans in stored order, with negative ids from their stable ids and minutes as a cap`() {
        val periods =
            listOf(
                AwayPeriodRecord("2027-04-05", "2027-04-09", "LIMITED", maxMinutes = 30, note = "Course"),
                AwayPeriodRecord("2027-03-10", "2027-03-12"),
                AwayPeriodRecord("2027-03-10", "2027-03-11", "NORMAL"),
            )

        val spans = DtoMapping.awaySpans(periods)

        assertTrue(spans.all { it.eventId < 0 })
        assertEquals(3, spans.map { it.eventId }.toSet().size)
        assertTrue(spans.all { it.kind == SpanKind.AWAY && it.name == "" })
        assertEquals(listOf(Availability.LIMITED, Availability.UNAVAILABLE, Availability.NORMAL), spans.map { it.availability })
        assertEquals(
            listOf(LocalDate.of(2027, 4, 9), LocalDate.of(2027, 3, 12), LocalDate.of(2027, 3, 11)),
            spans.map {
                it.last.toJavaLocalDate()
            },
        )
        assertEquals(listOf(1800, null, null), spans.map { it.capSec })
        assertEquals("Course", spans.first().note)
        // A period added before the others in time keeps every existing span's id.
        assertEquals(spans, DtoMapping.awaySpans(periods + AwayPeriodRecord("2027-01-01", "2027-01-02")).dropLast(1))
        // Once stored with ids, deleting a period keeps every other span's id.
        val stored = periods.mapIndexed { i, p -> p.copy(id = p.stableId(i)) }
        assertEquals(spans.drop(1), DtoMapping.awaySpans(stored.drop(1)))
        assertEquals(DtoMapping.awaySpans(listOf(stored[2])).single().eventId, spans[2].eventId)
    }
}
