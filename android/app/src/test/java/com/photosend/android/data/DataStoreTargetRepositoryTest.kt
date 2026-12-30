package com.photosend.android.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.photosend.android.model.Target
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class DataStoreTargetRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun newDataStoreFile(name: String): File {
        return File(tempFolder.newFolder(), "$name.preferences_pb")
    }

    private fun createDataStore(
        file: File,
        scope: CoroutineScope,
    ): DataStore<Preferences> {
        return PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { file },
        )
    }

    @Test
    fun getOrCreateClientDeviceIdPersistsAcrossRepositoryRecreation() = runTest {
        val file = newDataStoreFile("persist")
        val firstJob = SupervisorJob()
        val firstScope = CoroutineScope(firstJob + Dispatchers.IO)
        val firstCalls = AtomicInteger(0)
        val firstStore = createDataStore(file, firstScope)
        val firstRepo = DataStoreTargetRepository(
            dataStore = firstStore,
            scope = firstScope,
            deviceIdProvider = { "phone-x-${firstCalls.incrementAndGet()}" },
        )

        val id1 = firstRepo.getOrCreateClientDeviceId()
        val id2 = firstRepo.getOrCreateClientDeviceId()
        assertEquals("phone-x-1", id1)
        assertEquals(id1, id2)
        assertEquals(1, firstCalls.get())
        firstJob.cancelAndJoin()

        val secondJob = SupervisorJob()
        val secondScope = CoroutineScope(secondJob + Dispatchers.IO)
        val secondCalls = AtomicInteger(0)
        val secondStore = createDataStore(file, secondScope)
        val secondRepo = DataStoreTargetRepository(
            dataStore = secondStore,
            scope = secondScope,
            deviceIdProvider = { "phone-x-new-${secondCalls.incrementAndGet()}" },
        )
        try {
            val reloadedId = secondRepo.getOrCreateClientDeviceId()
            assertEquals("phone-x-1", reloadedId)
            assertEquals(0, secondCalls.get())
        } finally {
            secondJob.cancelAndJoin()
        }
    }

    @Test
    fun getOrCreateClientDeviceIdMigratesLegacyTargetsJsonAndSurvivesDeleteAll() = runTest {
        val file = newDataStoreFile("legacy-migration")
        val firstJob = SupervisorJob()
        val firstScope = CoroutineScope(firstJob + Dispatchers.IO)
        val firstStore = createDataStore(file, firstScope)

        val legacyTargets = listOf(
            Target(
                id = "t-blank",
                name = "Blank Device",
                lanHost = "192.168.1.20",
                port = 8787,
                deviceId = "   ",
            ),
            Target(
                id = "t-1",
                name = "Living Room Mac",
                lanHost = "192.168.1.20",
                tailscaleHost = "100.64.0.10",
                port = 8787,
                deviceId = "  legacy-device-id-1  ",
            ),
            Target(
                id = "t-2",
                name = "Office Mac",
                lanHost = "192.168.1.21",
                port = 8787,
                deviceId = "legacy-device-id-2",
            ),
        )
        firstStore.edit { prefs ->
            prefs[TARGETS_KEY] = json.encodeToString(ListSerializer(Target.serializer()), legacyTargets)
        }

        val generatorCalls = AtomicInteger(0)
        val repo = DataStoreTargetRepository(
            dataStore = firstStore,
            scope = firstScope,
            deviceIdProvider = { "generated-${generatorCalls.incrementAndGet()}" },
        )

        val migratedId = repo.getOrCreateClientDeviceId()
        assertEquals("legacy-device-id-1", migratedId)
        assertEquals(0, generatorCalls.get())
        assertEquals("legacy-device-id-1", firstStore.data.first()[CLIENT_DEVICE_ID_KEY])

        repo.deleteTarget("t-blank")
        repo.deleteTarget("t-1")
        repo.deleteTarget("t-2")
        assertTrue(repo.listTargets().isEmpty())
        assertEquals("legacy-device-id-1", firstStore.data.first()[CLIENT_DEVICE_ID_KEY])
        assertEquals("legacy-device-id-1", repo.getOrCreateClientDeviceId())
        firstJob.cancelAndJoin()

        val secondJob = SupervisorJob()
        val secondScope = CoroutineScope(secondJob + Dispatchers.IO)
        val secondStore = createDataStore(file, secondScope)
        val secondRepo = DataStoreTargetRepository(
            dataStore = secondStore,
            scope = secondScope,
            deviceIdProvider = { "generated-after-reopen" },
        )
        try {
            assertEquals("legacy-device-id-1", secondRepo.getOrCreateClientDeviceId())
        } finally {
            secondJob.cancelAndJoin()
        }
    }

    @Test
    fun getOrCreateClientDeviceIdHandlesConcurrentCallsOnce() = runTest {
        val file = newDataStoreFile("concurrent")
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        val store = createDataStore(file, scope)
        val calls = AtomicInteger(0)
        val repo = DataStoreTargetRepository(
            dataStore = store,
            scope = scope,
            deviceIdProvider = { "phone-x-${calls.incrementAndGet()}" },
        )
        try {
            val ids = (1..8).map {
                async(Dispatchers.IO) { repo.getOrCreateClientDeviceId() }
            }.awaitAll()
            assertEquals(1, ids.toSet().size)
            assertEquals("phone-x-1", ids.first())
            assertEquals(1, calls.get())
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun getOrCreateClientDeviceIdRegeneratesWhenStoredValueIsBlank() = runTest {
        val file = newDataStoreFile("blank-stored-id")
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        val store = createDataStore(file, scope)
        store.edit { prefs ->
            prefs[CLIENT_DEVICE_ID_KEY] = "   "
        }
        val repo = DataStoreTargetRepository(
            dataStore = store,
            scope = scope,
            deviceIdProvider = { "fresh-phone-x-id" },
        )
        try {
            val resolved = repo.getOrCreateClientDeviceId()
            assertEquals("fresh-phone-x-id", resolved)
            assertEquals("fresh-phone-x-id", store.data.first()[CLIENT_DEVICE_ID_KEY])
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun listTargetsReadsDirectlyFromDataStoreOnColdStart() = runTest {
        val file = newDataStoreFile("cold-start")
        val writerJob = SupervisorJob()
        val writerScope = CoroutineScope(writerJob + Dispatchers.IO)
        val dataStore = createDataStore(file, writerScope)
        val seeded = Target(
            id = "t-cold",
            name = "Living Room Mac",
            lanHost = "192.168.1.20",
            tailscaleHost = "100.64.0.10",
            port = 8787,
            deviceId = "dev-cold",
        )
        dataStore.edit { prefs ->
            prefs[TARGETS_KEY] = json.encodeToString(ListSerializer(Target.serializer()), listOf(seeded))
        }

        // Unadvanced StandardTestDispatcher guarantees the init StateFlow collector has not run.
        val unstartedDispatcher = StandardTestDispatcher(testScheduler)
        val collectorJob = Job()
        val collectorScope = CoroutineScope(collectorJob + unstartedDispatcher)
        val repo = DataStoreTargetRepository(
            dataStore = dataStore,
            scope = collectorScope,
        )
        try {
            assertTrue("Expected StateFlow cache to be empty before first emission", repo.targets.value.isEmpty())
            assertFalse("Expected targetsLoaded to be false before first emission", repo.targetsLoaded.value)
            val direct = repo.listTargets()
            assertEquals(listOf(seeded), direct)
            assertEquals(listOf(seeded), repo.targets.value)
            assertTrue("Expected targetsLoaded to be true after listTargets()", repo.targetsLoaded.value)
        } finally {
            collectorJob.cancel()
            writerJob.cancelAndJoin()
        }
    }

    @Test
    fun targetsLoadedTransitionsToTrueOnFirstEmissionAndAfterCrudMethods() = runTest {
        val file = newDataStoreFile("targets-loaded-emission")
        val storeJob = SupervisorJob()
        val storeScope = CoroutineScope(storeJob + Dispatchers.IO)
        val dataStore = createDataStore(file, storeScope)

        val dispatcher = StandardTestDispatcher(testScheduler)
        val collectorJob = Job()
        val collectorScope = CoroutineScope(collectorJob + dispatcher)
        val repo = DataStoreTargetRepository(
            dataStore = dataStore,
            scope = collectorScope,
        )
        try {
            assertFalse(repo.targetsLoaded.value)
            testScheduler.advanceUntilIdle()
            repo.targetsLoaded.first { it }
            assertTrue(repo.targetsLoaded.value)
        } finally {
            collectorJob.cancel()
            storeJob.cancelAndJoin()
        }

        // Verify direct CRUD operations also transition targetsLoaded to true before collector runs.
        val sample = Target(
            id = "t-crud",
            name = "Receiver",
            lanHost = "192.168.1.20",
            port = 47831,
            deviceId = "dev-crud",
        )
        val crudActions: List<suspend (DataStoreTargetRepository) -> Unit> = listOf(
            { it.listTargets() },
            { it.getTarget("missing") },
            { it.upsertTarget(sample) },
            { it.updateTarget("missing") { t -> t } },
            { it.deleteTarget("missing") },
        )
        crudActions.forEachIndexed { idx, action ->
            val crudFile = newDataStoreFile("targets-loaded-crud-$idx")
            val crudStoreJob = SupervisorJob()
            val crudStoreScope = CoroutineScope(crudStoreJob + Dispatchers.IO)
            val crudDataStore = createDataStore(crudFile, crudStoreScope)
            val unstartedJob = Job()
            val unstartedScope = CoroutineScope(unstartedJob + StandardTestDispatcher(testScheduler))
            val crudRepo = DataStoreTargetRepository(
                dataStore = crudDataStore,
                scope = unstartedScope,
            )
            try {
                assertFalse("Case $idx must start with targetsLoaded == false", crudRepo.targetsLoaded.value)
                action(crudRepo)
                assertTrue("Case $idx must set targetsLoaded == true", crudRepo.targetsLoaded.value)
            } finally {
                unstartedJob.cancel()
                crudStoreJob.cancelAndJoin()
            }
        }
    }

    @Test
    fun deleteTargetPreservesClientDeviceIdAndOtherTargets() = runTest {
        val file = newDataStoreFile("delete-preserves-id")
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        val store = createDataStore(file, scope)
        val repo = DataStoreTargetRepository(
            dataStore = store,
            scope = scope,
            deviceIdProvider = { "stable-client-id" },
        )
        try {
            val clientId = repo.getOrCreateClientDeviceId()
            val t1 = Target(
                id = "t-1",
                name = "Living Room Mac",
                lanHost = "192.168.1.20",
                port = 8787,
                deviceId = clientId,
            )
            val t2 = Target(
                id = "t-2",
                name = "Studio Mac",
                lanHost = "192.168.1.21",
                port = 8787,
                deviceId = clientId,
            )
            repo.upsertTarget(t1)
            repo.upsertTarget(t2)

            repo.deleteTarget("t-1")
            assertEquals(listOf(t2), repo.listTargets())
            assertEquals(clientId, store.data.first()[CLIENT_DEVICE_ID_KEY])
            assertEquals(clientId, repo.getOrCreateClientDeviceId())
            assertNotEquals("", clientId)
        } finally {
            job.cancelAndJoin()
        }
    }

    companion object {
        private val TARGETS_KEY = stringPreferencesKey("targets_json")
        private val CLIENT_DEVICE_ID_KEY = stringPreferencesKey("client_device_id")
    }
}
