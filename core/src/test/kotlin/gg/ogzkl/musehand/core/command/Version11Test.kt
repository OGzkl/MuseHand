package gg.ogzkl.musehand.core.command

import kotlin.test.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*

class Version11Test {
    private val clock = FakeClock()
    private val phone = FakePhone(clock)
    private val dispatcher = PhoneDispatcher(phone, clock)
    private fun args(vararg pairs: Pair<String, String>) = JsonObject(pairs.associate { it.first to JsonPrimitive(it.second) })
    private fun JsonObject.payload() = getValue("payload").jsonObject
    private fun JsonObject.state() = payload().getValue("delivery").jsonPrimitive.content
    private fun JsonObject.ok() = this["ok"] == JsonPrimitive(true)
    private fun item(text: String, y: Int) = ScreenItem(text, 0.0, y.toDouble(), 50.0, y + 1.0,
        app = phone.pkg, windowId = 1, listKey = "root/1")

    @Test fun duplicateConflictAndPrivateStatus() = runTest {
        phone.show("private" to (100.0 to 100.0))
        val id = args("operation_id" to "a")
        val tap = args("operation_id" to "a", "label" to "private")
        assertEquals("delivered", dispatcher.handle("phone.tap", tap).state())
        val replay = dispatcher.handle("phone.tap", tap)
        assertTrue(replay.ok())
        assertFalse("private" in replay.toString())
        assertEquals("conflict", dispatcher.handle("phone.home", id).state())
        assertEquals("delivered", dispatcher.handle("phone.operation", id).state())
        assertEquals("unknown", dispatcher.handlePaired("other", "phone.operation", id).state())
        assertEquals(1, phone.taps.size)
        assertTrue(phone.globals.isEmpty())
    }

    @Test fun concurrentRetryCannotEnterQueue() = runTest {
        val arrived = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val slow = object : PhoneActions by phone {
            override suspend fun global(action: GlobalAction): Boolean {
                arrived.complete(Unit)
                release.await()
                return phone.global(action)
            }
        }
        val d = PhoneDispatcher(slow, clock)
        val id = args("operation_id" to "same")
        val first = async { d.handle("phone.back", id) }
        arrived.await()
        assertEquals("in_flight", d.handle("phone.back", id).state())
        release.complete(Unit)
        first.await()
        assertEquals(1, phone.globals.size)
    }

    @Test fun lostResponseDuringInputCannotTriggerSecondWrite() = runTest {
        val device = object : PhoneActions by phone {
            override suspend fun global(action: GlobalAction): Boolean {
                phone.global(action)
                throw kotlinx.coroutines.CancellationException()
            }
        }
        val d = PhoneDispatcher(device, clock)
        val id = args("operation_id" to "cancel")
        assertFailsWith<kotlinx.coroutines.CancellationException> { d.handle("phone.back", id) }
        assertEquals("unknown", d.handle("phone.back", id).state())
        assertEquals(1, phone.globals.size)
    }

    @Test fun latePageResumesOnlyChecks() = runTest {
        phone.show("Start" to (100.0 to 100.0))
        val plan = "ADVPILOT 1; TAP Start; SEE Done; END"
        val first = dispatcher.handle("phone.run", args("plan" to plan, "operation_id" to "p"))
        assertEquals("unknown", first.state())
        assertEquals(1, first.payload()["completed_steps"]!!.jsonPrimitive.int)
        phone.show("Done" to (100.0 to 100.0))
        assertFalse(dispatcher.handle("phone.run", args("plan" to plan.replace("Done", "Other"), "resume_from" to "p")).ok())
        val resumed = dispatcher.handle("phone.run", args("plan" to plan, "operation_id" to "q", "resume_from" to "p"))
        assertEquals("verified", resumed.state())
        assertEquals(1, phone.taps.size)
    }

    @Test fun trimKeepsTargetsButNeverCreatesFalseUniqueness() = runTest {
        phone.items = (1..400).map { item("row$it", it) }.toMutableList()
        phone.items[0] = item("same", 1)
        phone.items += item("same", 780).copy(row = 4)
        phone.items += item("", 800).copy(editable = true)
        phone.items += item("Send", 840).copy(clickable = true)
        val screen = dispatcher.handle("phone.screen", buildJsonObject { put("detailed", true); put("prefer", "row400") }).payload()
        assertEquals(JsonPrimitive(true), screen["truncated"])
        assertEquals(300, screen["texts"]!!.jsonArray.size)
        assertTrue("row400" in screen.toString() && "Send" in screen.toString() && "editable" in screen.toString())
        val denied = dispatcher.handle("phone.tap", args("label" to "same"))
        assertEquals("not_sent", denied.state())
        assertEquals(2, denied.payload()["candidates"]!!.jsonArray.size)
        assertTrue(dispatcher.handle("phone.tap", buildJsonObject { put("label", "same"); put("row", 4) }).ok())
        assertEquals(1, phone.taps.size)
    }

    @Test fun waitCannotUseEmptyOrSwitchedPage() = runTest {
        val q = args("text_gone" to "loading")
        assertFalse(dispatcher.handle("phone.wait", q).ok())
        phone.items.add(item("ready", 10))
        assertTrue(dispatcher.handle("phone.wait", q).ok())
        val switched = object : PhoneActions by phone {
            override suspend fun awaitChange(clock: Clock, after: Long, timeoutMs: Long) {
                phone.windowValue++
                clock.sleep(timeoutMs)
            }
        }
        assertFalse(PhoneDispatcher(switched, clock).handle("phone.wait", q).ok())
    }

    @Test fun boundedListWithPartialCardsAndRelocation() = runTest {
        fun cell(label:String,row:Int,col:Int=0)=item(label,50*row).copy(row=row,column=col)
        phone.items=mutableListOf(cell("First",1),cell("Second",1,1),cell("Long title",2))
        val adapter=object:PhoneActions by phone {
            override suspend fun moveList(pkg:String,window:Int,path:String,touch:Long,down:Boolean,amount:Float):Boolean {
                assertTrue(amount in .4f.. .9f)
                phone.items=mutableListOf(cell("Long title",2),cell("Price",2),cell("Last",3))
                return true
            }
        }
        val d=PhoneDispatcher(adapter,clock)
        val result=d.handle("phone.read_list",buildJsonObject {
            put("package",phone.pkg)
            put("stop_text","Last")
        }).payload()
        assertEquals(JsonPrimitive(1),result["merged"])
        val cards=result.getValue("cards").jsonArray
        assertEquals(4,cards.size)
        val found=d.handle("phone.read_list",buildJsonObject {
            put("package",phone.pkg)
            put("item_key",cards.last().jsonObject.getValue("item_key"))
        }).payload()
        assertEquals(JsonPrimitive("target_found"),found["stopped_by"])
        assertTrue(phone.taps.isEmpty())
    }

    @Test fun navigationNeedsVerifiedEdgesAndMatchingVersion() {
        var version=12L
        val adapter=object:PhoneActions by phone {
            override fun packageVersion(pkg:String)=version
        }
        val graph=LocalNavigation(adapter)
        val pkg=checkNotNull(phone.pkg)
        val id="$pkg:id/next"
        val s=ScreenSnapshot(400.0,800.0,listOf(item("Next",40).copy(resourceId=id,clickable=true)),pkg)
        val a=VisualFrame.State(pkg,1,0,400.0,800.0,1,1,false,setOf(pkg),1L,0L)
        val b=a.copy(structural=2)
        val c=a.copy(structural=3)
        val p=Params(buildJsonObject { put("resource_id",id); put("navigation",true); put("destination","3") })
        fun suggest()=mutableMapOf<String,JsonElement>().also { graph.suggest(p,a,s,it) }
        graph.learn(p,a,b,s,true,mutableMapOf())
        graph.learn(p,b,c,s,true,mutableMapOf())
        assertEquals(JsonPrimitive(2),suggest()["remaining_steps"])
        graph.learn(p,a,b,s,false,mutableMapOf())
        assertNull(suggest()["next_resource_id"])
        graph.learn(p,a,b,s,true,mutableMapOf())
        version++
        assertNull(suggest()["next_resource_id"])
    }

    @Test fun duplicateReplaceSkipsOnlyMatchingField() = runTest {
        phone.field=TextField("same",4,4,ref="field")
        val result=dispatcher.handle("phone.type",buildJsonObject {
            put("text","same"); put("clear",true); put("skip_duplicate",true)
        })
        assertEquals(JsonPrimitive(true),result.payload()["already_satisfied"])
        assertEquals("same",phone.field?.text)
    }

    @Test fun roiInvalidatesOnScopeAndExpiry() {
        val h=RegionHistory()
        fun page(s:String)=ScreenSnapshot(400.0,800.0,listOf(item(s,100)),phone.pkg)
        assertNull(h.update("a",page("one"),0))
        assertNotNull(h.update("a",page("two"),100))
        assertNull(h.update("b",page("one"),200))
        assertNull(h.update("b",page("two"),5500))
        assertNull(h.update("b",page("one").copy(protectedContent=true),5600))
    }

    @Test fun popupRequiresSystemNegativeButtonAndRecognizedTitle() {
        val button=item("Not now",50).copy(clickable=true,dialogPart="android:id/button2")
        val title=item("Update available",10).copy(dialogPart="android:id/alertTitle")
        val p=Params(buildJsonObject { put("dismiss_popup",true) })
        val s=ScreenSnapshot(400.0,800.0,listOf(title,button),phone.pkg)
        assertNotNull(ControlGoal.resolve(p,s,button))
        assertNull(ControlGoal.resolve(p,s.copy(items=listOf(button)),button))
        assertNull(ControlGoal.resolve(p,s,button.copy(dialogPart=null)))
    }

    @Test fun overlapHandlesStickyHeaderAndAmbiguity() {
        assertEquals(3, PageQueries.overlap(listOf("header","A","B","C"), listOf("header","B","C","D")))
        assertNull(PageQueries.overlap(listOf("A","B","C"), listOf("header","B","C","D")))
        assertNull(PageQueries.overlap(listOf("A","A"), listOf("A","A","B")))
        assertNull(PageQueries.overlap(listOf("A","B"), listOf("C","D")))
    }

    @Test fun settingsListPreservesLaterRepeatedRowsAndStops() = runTest {
        phone.pkg = "com.android.settings"
        fun show(vararg values: String) {
            phone.items = values.mapIndexed { i, value -> item(value, i * 50) }.toMutableList()
        }
        show("A","B","C","D")
        var scrolls = 0
        val list = object : PhoneActions by phone {
            override suspend fun scrollList(window: Int, path: String, touch: Long): Boolean {
                scrolls++
                show("C","D","E","B")
                return true
            }
        }
        val result = PhoneDispatcher(list, clock).handle("phone.read_list", args()).payload()
        assertEquals(listOf("A","B","C","D","E","B"), result["rows"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("no_progress", result["stopped_by"]!!.jsonPrimitive.content)
        assertEquals(2, scrolls)
    }

    @Test fun incompleteSnapshotCannotAuthorizeTapOrAbsence() = runTest {
        phone.show("Next" to (50.0 to 100.0))
        val partial = object : PhoneActions by phone {
            override suspend fun snapshot() = phone.snapshot().copy(incomplete = true)
        }
        val d = PhoneDispatcher(partial, clock)
        assertEquals("not_sent", d.handle("phone.tap", args("label" to "Next")).state())
        assertFalse(d.handle("phone.wait", args("text_gone" to "loading")).ok())
        assertTrue(phone.taps.isEmpty())
    }

    @Test fun touchDuringScrollDiscardsRowsAndDoesNotScrollAgain() = runTest {
        phone.pkg = "com.android.settings"
        phone.items.add(item("before", 40))
        var touches = 0L
        val device = object : PhoneActions by phone {
            override fun touchEpoch() = touches
            override suspend fun scrollList(window: Int, path: String, touch: Long): Boolean {
                touches++
                return true
            }
        }
        val result = PhoneDispatcher(device, clock).handle("phone.read_list", args())
        assertFalse(result.ok())
        assertEquals(1L, touches)
        assertFalse("rows" in result.payload())
    }

    @Test fun expiredGenerationStopsFallbackBeforeWrite() = runTest {
        val gate = CommandGate()
        val device = object : PhoneActions by phone {
            override suspend fun focusedField(): TextField {
                gate.expireAll()
                return TextField("", 0, 0)
            }
        }
        val d = PhoneDispatcher(device, clock, gate = gate)
        val result = d.handle("phone.type", args("text" to "hello"))
        assertEquals("not_sent", result.state())
        assertNull(phone.field)
    }

    @Test fun switchingAppsDiscardsList() = runTest {
        phone.pkg = "com.android.settings"
        phone.items.add(item("original", 40))
        val list = object : PhoneActions by phone {
            override suspend fun scrollList(window: Int, path: String, touch: Long): Boolean {
                phone.pkg = "other"
                return true
            }
        }
        val response = PhoneDispatcher(list, clock).handle("phone.read_list", args())
        assertFalse(response.ok())
        assertFalse("original" in response.toString())
    }
}
