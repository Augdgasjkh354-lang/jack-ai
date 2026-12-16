package com.jack.ai.data

import android.app.Application
import com.jack.ai.features.withInbox
import com.jack.ai.tools.ContextNote
import com.jack.ai.tools.TaskCheckpoint
import com.jack.ai.tools.runBackgroundWork
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RoutineProjectBoundaryTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val p = Project(id = "private-project", name = "项目", isolated = true)
    private val routine = Routine(id = "private-routine", kind = "task", title = "项目独有任务标题", prompt = "项目独有提示词",
        hour = 8, minute = 0, sourceProjects = setOf(p.id))

    @Test fun ambiguousOrMissingSourcesCannotStartEitherModelEntry() = runBlocking {
        val store = Store(app)
        assertNull(store.loadConversation(routine.convId))
        assertTrue(runCatching { Routines.runTask(app, routine) }.exceptionOrNull() is TaskCheckpoint.Blocked)
        assertTrue(runCatching { runBackgroundWork(app, routine) }.exceptionOrNull() is TaskCheckpoint.Blocked)

        val public = Project(id = "public", name = "普通项目")
        store.saveProjects(listOf(p, public))
        val mixed = routine.copy(sourceProjects = setOf(p.id, public.id))
        assertTrue(runCatching { Routines.runTask(app, mixed) }.exceptionOrNull() is TaskCheckpoint.Blocked)
        assertTrue(runCatching { runBackgroundWork(app, mixed) }.exceptionOrNull() is TaskCheckpoint.Blocked)
    }

    @Test fun privateScheduleDoesNotAppearInPublicPromptOrOpenInbox() {
        val store = Store(app)
        store.saveProjects(listOf(p))
        store.saveRoutines(listOf(routine))
        val skills = setOf(SkillIds.ROUTINE)
        assertFalse(ContextNote.build(app, store, Conversation(), skills).contains(routine.title))
        assertTrue(ContextNote.build(app, store, Conversation(projectId = p.id), skills).contains(routine.title))
        val scope = routineProject(routine.sourceProjects, store.loadProjects())
        assertEquals(p.id, scope?.id)
        assertNotEquals(TaskCheckpoint.keyOf(routine.prompt), routine.checkpointKey(routine.prompt, scope))
        assertThrows(TaskCheckpoint.Blocked::class.java) {
            routine.copy(privateSourceProjectId = p.id).projectScope(listOf(p.copy(isolated = false)))
        }
        val item = routine.inbox("结果")
        val delivered = emptyList<Conversation>().withInbox(listOf(item), 1, mapOf(item.convId to p.id)).single()
        assertTrue(delivered.isolatedIn(listOf(p)))
        assertFalse(delivered.globalAllowed(p))
    }
}
