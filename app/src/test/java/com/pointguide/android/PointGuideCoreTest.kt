package com.pointguide.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PointGuideCoreTest {

    private fun sparseConfig(): GuideConfig = GuideConfig(
        viewAspect = 1.0,
        activationMode = "regions",
        maxDistance = 0.04,
        points = listOf(
            Phosphene("edge_far", 0.22, 0.50),
            Phosphene("inner_near", 0.38, 0.50),
            Phosphene("outside", 0.85, 0.50),
        ),
    )

    @Test
    fun boxContainmentLightsClosestToCenterAndGapExtinguishes() {
        val mapper = PointMapper(sparseConfig())
        val box = Box(0.20, 0.35, 0.60, 0.65)
        val hit = mapper.update(box.centerX to box.centerY, 0.0, 1.0, box)
        assertEquals("inner_near", hit.pointId)
        assertEquals("active", hit.reason)

        val empty = Box(0.62, 0.40, 0.78, 0.60)
        val miss = mapper.update(empty.centerX to empty.centerY, 33.0, 1.0, empty)
        assertNull(miss.pointId)
        assertEquals("outside_coverage", miss.reason)
    }

    @Test
    fun multipleCandidatesRequireExplicitSelection() {
        val locker = TargetLocker<String>(graceMs = 200.0) {
            object : FrameTrackerBackend<String> {
                private var b: Box? = null
                override fun start(frame: String, box: Box) { b = box }
                override fun update(frame: String): Box? = b
            }
        }
        val dets = listOf(
            Detection(Box(0.1, 0.1, 0.3, 0.4), 0.9, "cup"),
            Detection(Box(0.7, 0.1, 0.9, 0.4), 0.95, "bottle"),
        )
        val res = locker.update("f0", dets, 0.0)
        assertEquals("ambiguous", res.status)
        assertNull(res.box)
    }

    @Test
    fun bundled50PointAssetParsesCleanly() {
        val file = File("src/main/assets/simulation_50.json")
        assertTrue("Expected asset file at ${file.absolutePath}", file.isFile)
        val cfg = ConfigLoader.parse(file.readText())
        assertEquals(50, cfg.points.size)
        assertEquals("regions", cfg.activationMode)
        assertNotNull(cfg.points.firstOrNull { it.shape == "irregular" })
    }

    @Test
    fun handGuidanceBlinksWhileApproachingAndMergesWhenAligned() {
        val targetBox = Box(0.68, 0.40, 0.84, 0.60)
        val farHand = HandDetection(Box(0.18, 0.42, 0.32, 0.58), 0.25, 0.50, 0.92)
        val on = HandGuidanceEvaluator.evaluate(farHand, "edge_far", targetBox, "outside", 50.0)
        assertEquals("approaching", on.status)
        assertTrue(on.blinkOn)
        assertTrue(!on.aligned)

        val off = HandGuidanceEvaluator.evaluate(farHand, "edge_far", targetBox, "outside", 750.0)
        assertEquals("approaching", off.status)
        assertTrue(!off.blinkOn)

        val nearHand = HandDetection(Box(0.65, 0.42, 0.80, 0.58), 0.74, 0.50, 0.94)
        val aligned = HandGuidanceEvaluator.evaluate(nearHand, "outside", targetBox, "outside", 750.0)
        assertTrue(aligned.aligned)
        assertTrue(aligned.blinkOn)
        assertEquals("outside", aligned.pointId)
    }

    @Test
    fun focusedCupFilterMaintainsLockAcrossCupAndBottleAndReacquiresAcrossSlowStride() {
        val locker = TargetLocker<String>(graceMs = 300.0) {
            object : FrameTrackerBackend<String> {
                private var b: Box? = null
                override fun start(frame: String, box: Box) { b = box }
                override fun update(frame: String): Box? = b
            }
        }.apply {
            singleClassFilter = true
            equivalentLabels = setOf("cup", "bottle")
        }

        val cupBox = Box(0.60, 0.20, 0.76, 0.52)
        val first = locker.update("f0", listOf(Detection(cupBox, 0.35, "cup")), 0.0)
        assertEquals("tracking", first.status)
        assertEquals("cup", first.label)

        // Same transparent tumbler flipped to "bottle" with low confidence must stay locked
        val switched = locker.update("f1", listOf(Detection(cupBox, 0.23, "bottle")), 50.0)
        assertEquals("tracking", switched.status)
        assertEquals("bottle", switched.label)

        // Lose target past grace window, then re-acquire at a shifted position across stride gaps (>250ms apart, conf 0.24)
        val lost = locker.update("f2", emptyList(), 500.0)
        assertEquals("lost", lost.status)

        val shiftedBox = Box(0.30, 0.25, 0.46, 0.57)
        locker.update("f3", listOf(Detection(shiftedBox, 0.24, "cup")), 600.0)
        locker.update("f4", listOf(Detection(shiftedBox, 0.24, "bottle")), 920.0)
        val reacquired = locker.update("f5", listOf(Detection(shiftedBox, 0.24, "cup")), 1240.0)
        assertEquals("tracking", reacquired.status)
        assertEquals("model_reacquired", reacquired.source)
    }

    @Test
    fun paddedCanvasLayoutRoundTripsEdgesAndCenter() {
        val layout = PaddedCanvasLayout.create(640, 480, maxDim = 320, padFrac = 0.12)
        assertEquals(320, layout.canvasW)
        assertEquals(240, layout.canvasH)

        assertEquals(0.5, layout.unmapX(0.5), 1e-4)
        assertEquals(0.5, layout.unmapY(0.5), 1e-4)

        val leftPx = layout.padX / layout.canvasW
        val topPx = layout.padY / layout.canvasH
        val rightPx = (layout.padX + layout.innerW) / layout.canvasW
        val bottomPx = (layout.padY + layout.innerH) / layout.canvasH

        assertEquals(0.0, layout.unmapX(leftPx), 1e-4)
        assertEquals(0.0, layout.unmapY(topPx), 1e-4)
        assertEquals(1.0, layout.unmapX(rightPx), 1e-4)
        assertEquals(1.0, layout.unmapY(bottomPx), 1e-4)
    }

    @Test
    fun directionalLeadAnchorMovesTowardTargetWithoutOvershoot() {
        val targetRight = Box(0.75, 0.45, 0.85, 0.55)
        val (lx, ly) = HandGuidanceEvaluator.computeLeadAnchor(0.40, 0.50, 0.04, targetRight)
        assertEquals(0.44, lx, 1e-4)
        assertEquals(0.50, ly, 1e-4)

        // When closer than leadOffset, clamp to target center without overshooting
        val (cx, cy) = HandGuidanceEvaluator.computeLeadAnchor(0.79, 0.50, 0.04, targetRight)
        assertEquals(0.80, cx, 1e-4)
        assertEquals(0.50, cy, 1e-4)

        // Without target, fall back upward
        val (ux, uy) = HandGuidanceEvaluator.computeLeadAnchor(0.50, 0.50, 0.04, null)
        assertEquals(0.50, ux, 1e-4)
        assertEquals(0.46, uy, 1e-4)
    }

    @Test
    fun handAlignmentDebouncerSuppressesSingleFrameFlicker() {
        val debouncer = HandAlignmentDebouncer(enterDwellMs = 150.0, exitGraceMs = 150.0)
        val targetBox = Box(0.68, 0.40, 0.84, 0.60)
        val farHand = HandDetection(Box(0.18, 0.42, 0.32, 0.58), 0.25, 0.50, 0.92)
        val nearHand = HandDetection(Box(0.65, 0.42, 0.80, 0.58), 0.74, 0.50, 0.94)

        // Single aligned frame should not flip immediately
        assertTrue(!debouncer.evaluate(nearHand, "outside", targetBox, "outside", 0.0).aligned)
        assertTrue(!debouncer.evaluate(nearHand, "outside", targetBox, "outside", 100.0).aligned)
        // Sustained past 150ms enters aligned
        assertTrue(debouncer.evaluate(nearHand, "outside", targetBox, "outside", 160.0).aligned)
        // Brief dip stays aligned
        assertTrue(debouncer.evaluate(farHand, "edge_far", targetBox, "outside", 220.0).aligned)
        // Sustained miss past 150ms exits aligned
        assertTrue(!debouncer.evaluate(farHand, "edge_far", targetBox, "outside", 380.0).aligned)
    }

    @Test
    fun configLoaderRejectsUnsafeParamsAndParsesYamlAzElDegrees() {
        val badCurrent = """
            {
              "homography": [[1,0,0],[0,1,0],[0,0,1]],
              "points": [{"id": "P1", "x": 0.5, "y": 0.5, "channel_id": 0, "current_ma": 3.0}]
            }
        """.trimIndent()
        var threw = false
        try {
            ConfigLoader.parse(badCurrent)
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Expected current_ma > 2.5 to throw", threw)

        val dupChannel = """
            {
              "homography": [[1,0,0],[0,1,0],[0,0,1]],
              "points": [
                {"id": "P1", "x": 0.3, "y": 0.5, "channel_id": 2},
                {"id": "P2", "x": 0.7, "y": 0.5, "channel_id": 2}
              ]
            }
        """.trimIndent()
        threw = false
        try {
            ConfigLoader.parse(dupChannel)
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Expected duplicate enabled channel_id to throw", threw)

        // YAML az=0.5 deg should be treated as visual-angle degrees, not normalized 0.5
        val yaml = """
            name: TestYaml
            view_fov_deg: 20
            target_classes: [cup, bottle]
            points:
              - id: E1
                az: 0.5
                el: 0.5
                channel_id: 0
                current_ma: 1.2
        """.trimIndent()
        val cfg = ConfigLoader.parseAny(yaml)
        assertEquals("TestYaml", cfg.name)
        assertEquals(listOf("cup", "bottle"), cfg.targetClasses)
        assertEquals(0.5 + 0.5 / 20.0, cfg.points[0].x, 1e-4)
        assertEquals(0.5 - 0.5 / 20.0, cfg.points[0].y, 1e-4)

        // Bundled 16-point and 36-point assets must also pass strict validation
        val cfg16 = ConfigLoader.parse(File("src/main/assets/epilepsy_16_8x2.json").readText())
        assertEquals(16, cfg16.points.size)
        val cfg36 = ConfigLoader.parse(File("src/main/assets/simulation.json").readText())
        assertEquals(36, cfg36.points.size)
    }

    @Test
    fun handLockTrackerResistsHijackAndHoldsAcrossCupOcclusion() {
        val tracker = HandLockTracker(missGraceMs = 220.0, occlusionGraceMs = 360.0, lockStickyMs = 650.0)
        val debouncer = HandAlignmentDebouncer(enterDwellMs = 150.0, exitGraceMs = 150.0)
        val cupBox = Box(0.68, 0.40, 0.84, 0.60)

        // Patient's right hand starts approaching from left-bottom
        val patientT0 = HandDetection(Box(0.28, 0.55, 0.42, 0.72), 0.35, 0.62, 0.92, "Right")
        val locked0 = tracker.update(listOf(patientT0), cupBox, 0.0)
        assertEquals("Right", locked0?.handedness)

        // Experimenter's left hand enters right next to cup while patient's hand moves slightly
        val patientT1 = HandDetection(Box(0.32, 0.53, 0.46, 0.70), 0.39, 0.60, 0.91, "Right")
        val experimenter = HandDetection(Box(0.64, 0.38, 0.78, 0.54), 0.71, 0.46, 0.95, "Left")
        val locked1 = tracker.update(listOf(experimenter, patientT1), cupBox, 50.0)
        assertEquals("Right", locked1?.handedness)
        assertEquals(0.39, locked1!!.palmX, 1e-4)

        // Patient's hand briefly disappears for 1 frame while only distant experimenter hand is visible -> hold patient hand
        val heldOverTeleport = tracker.update(listOf(experimenter), cupBox, 90.0)
        assertEquals("Right", heldOverTeleport?.handedness)
        assertEquals(0.39, heldOverTeleport!!.palmX, 1e-4)

        // Patient's hand smoothly approaches cup and enters aligned state
        val patientMid = HandDetection(Box(0.49, 0.48, 0.63, 0.64), 0.56, 0.55, 0.92, "Right")
        tracker.update(listOf(patientMid), cupBox, 130.0)
        val patientNear = HandDetection(Box(0.64, 0.42, 0.80, 0.58), 0.74, 0.50, 0.93, "Right")
        val hNear1 = tracker.update(listOf(patientNear), cupBox, 170.0)
        debouncer.evaluate(hNear1, "outside", cupBox, "outside", 170.0)
        val hNear2 = tracker.update(listOf(patientNear), cupBox, 330.0)
        val alignedBeforeOccl = debouncer.evaluate(hNear2, "outside", cupBox, "outside", 330.0)
        assertTrue(alignedBeforeOccl.aligned)

        // Cup occludes hand for 250ms: tracker holds hand and aligned state does NOT reset
        val heldDuringOccl = tracker.update(emptyList(), cupBox, 580.0)
        assertNotNull(heldDuringOccl)
        val alignedDuringOccl = debouncer.evaluate(heldDuringOccl, "outside", cupBox, "outside", 580.0)
        assertTrue(alignedDuringOccl.aligned)

        // After occlusion grace (>360ms since lastSeen=330 -> >690ms), hand releases cleanly
        val released = tracker.update(emptyList(), cupBox, 750.0)
        assertNull(released)
        val afterRelease = debouncer.evaluate(released, null, cupBox, "outside", 750.0)
        assertTrue(!afterRelease.aligned)
    }

    @Test
    fun targetLockerSurvivesClassFlickerAndBriefTrackerOcclusion() {
        val locker = TargetLocker<String>(graceMs = 800.0) {
            object : FrameTrackerBackend<String> {
                override fun start(frame: String, box: Box) = Unit
                override fun update(frame: String): Box? = null // Simulate occluded tracker failure
            }
        }
        val cupBox = Box(0.55, 0.30, 0.72, 0.58)
        val initial = locker.update("f0", listOf(Detection(cupBox, 0.40, "cup")), 0.0)
        assertEquals("tracking", initial.status)

        // Container label flicker (cup -> vase) should stay locked seamlessly
        val flickered = locker.update("f1", listOf(Detection(cupBox, 0.28, "vase")), 100.0)
        assertEquals("tracking", flickered.status)

        // Unrelated label flicker (e.g. cell phone) + occluded tracker should hold during grace instead of instant lost
        val occluded = locker.update("f2", listOf(Detection(cupBox, 0.30, "cell phone")), 400.0)
        assertEquals("tracking", occluded.status)
        assertEquals("hold", occluded.source)

        // Past grace window without matching detection transitions cleanly to lost
        val lost = locker.update("f3", emptyList(), 1000.0)
        assertEquals("lost", lost.status)
    }

    @Test
    fun quanlanDiscoveryPacketEncodesRealSerialMask() {
        val pkt = QuanlanStimulatorClient.buildDiscoveryPacket(
            ipBytes = byteArrayOf(192.toByte(), 168.toByte(), 101.toByte(), 20.toByte()),
            tcpPort = 19216,
            serial = "390025310061",
        )
        assertEquals(30, pkt.size)
        val maskHex = pkt.copyOfRange(12, 22).joinToString("") { "%02X".format(it) }
        assertEquals("F039FFFFFFFF25310061", maskHex)
        val expectedCrc = QuanlanStimulatorClient.crc16(pkt, 0, 28)
        val actualCrc = ((pkt[29].toInt() and 0xFF) shl 8) or (pkt[28].toInt() and 0xFF)
        assertEquals(expectedCrc, actualCrc)
    }

    @Test
    fun handLandmarkSmootherDampsJitterAndClampsOccludedFingerSpike() {
        val smoother = HandLandmarkSmoother()
        val base = List(21) { i -> Landmark2D(0.40 + i * 0.005, 0.50 + i * 0.004) }
        val s0 = smoother.smooth(base, 0.0)
        assertEquals(21, s0.size)
        assertEquals(base[8].x, s0[8].x, 1e-6)

        // Small high-frequency jitter on index fingertip (landmark 8) should be damped
        val jittered = base.toMutableList().apply {
            this[8] = Landmark2D(base[8].x + 0.025, base[8].y - 0.020)
        }
        val s1 = smoother.smooth(jittered, 33.0)
        val dampedDeltaX = kotlin.math.abs(s1[8].x - s0[8].x)
        assertTrue("Expected jitter to be damped, got $dampedDeltaX", dampedDeltaX < 0.015)

        // Sudden occluded-finger spike (0.35 jump on landmark 20 while palm stays still) should be strongly clamped
        val spiked = base.toMutableList().apply {
            this[20] = Landmark2D(base[20].x + 0.35, base[20].y - 0.30)
        }
        val s2 = smoother.smooth(spiked, 66.0)
        val spikeDeltaX = kotlin.math.abs(s2[20].x - s1[20].x)
        assertTrue("Expected single-frame finger spike to be clamped, got $spikeDeltaX", spikeDeltaX < 0.04)
    }

    @Test
    fun targetLockerReacquiresAfterLongAbsenceAngleChangeAndWithMultipleSameClassObjects() {
        // Case 1: Object lost for >15 seconds (past old 8s limit) and returns from a new angle (appearanceScore low)
        val locker1 = TargetLocker<String>(graceMs = 300.0) {
            object : FrameTrackerBackend<String> {
                override fun start(frame: String, box: Box) = Unit
                override fun update(frame: String): Box? = null
                override fun appearanceMatches(frame: String, candidate: Box): Boolean = false
                override fun appearanceScore(frame: String, candidate: Box): Double = 0.20
            }
        }
        val origBox = Box(0.55, 0.30, 0.72, 0.58)
        assertEquals("tracking", locker1.update("f0", listOf(Detection(origBox, 0.55, "cup")), 0.0).status)
        assertEquals("lost", locker1.update("f1", emptyList(), 500.0).status)
        assertTrue(locker1.isLost())

        // 16 seconds later, cup reappears from a different angle & slightly shifted position
        val returnedBox1 = Box(0.42, 0.32, 0.58, 0.60)
        val returnedBox2 = Box(0.44, 0.33, 0.60, 0.61)
        locker1.update("f2", listOf(Detection(returnedBox1, 0.36, "cup")), 16000.0)
        val relocked = locker1.update("f3", listOf(Detection(returnedBox2, 0.38, "cup")), 16450.0)
        assertEquals("tracking", relocked.status)
        assertEquals("model_reacquired", relocked.source)
        assertTrue(!locker1.isLost())

        // Case 2: Multiple same-class objects visible after loss -> picks the one matching appearance & proximity
        val locker2 = TargetLocker<String>(graceMs = 300.0) {
            object : FrameTrackerBackend<String> {
                override fun start(frame: String, box: Box) = Unit
                override fun update(frame: String): Box? = null
                override fun appearanceScore(frame: String, candidate: Box): Double =
                    if (candidate.centerX > 0.5) 0.78 else 0.15
            }
        }
        val rightCup = Box(0.60, 0.30, 0.76, 0.56)
        val leftBottle = Box(0.10, 0.30, 0.24, 0.56)
        locker2.lock("f0", rightCup, 0.0, "cup", manual = false)
        assertEquals("lost", locker2.update("f1", emptyList(), 500.0).status)

        val multiDets = listOf(Detection(leftBottle, 0.70, "bottle"), Detection(rightCup, 0.45, "cup"))
        locker2.update("f2", multiDets, 10000.0)
        val picked = locker2.update("f3", multiDets, 10450.0)
        assertEquals("tracking", picked.status)
        assertEquals("model_reacquired", picked.source)
        assertEquals(rightCup.centerX, picked.box!!.centerX, 1e-4)
    }
}
