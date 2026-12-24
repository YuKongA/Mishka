package top.yukonga.mishka.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TailscaleRuntimeTest {
    @Test
    fun exitReadinessIsIndependentOfPeerStateAndResetsOnStop() = with(TailscaleRuntime) {
        try {
            update(TailscalePhase.Connecting)
            updateExit("""{"phase":"pending","node":""}""".encodeToByteArray())
            assertEquals(TailscaleExitPhase.Pending, exitState.value.phase)
            update(TailscalePhase.Connected)
            assertEquals(TailscaleExitPhase.Pending, exitState.value.phase)

            updateExit("""{"phase":"active","node":"exit.example.ts.net"}""".encodeToByteArray())
            assertEquals(TailscaleExitStatus(TailscaleExitPhase.Active, "exit.example.ts.net"), exitState.value)
            updateExit("""{"phase":"error","node":""}""".encodeToByteArray())
            assertEquals(TailscaleExitPhase.Error, exitState.value.phase)
            assertEquals(TailscalePhase.Connected, state.value.phase)

            update(TailscalePhase.Stopped)
            assertEquals(TailscaleExitStatus(), exitState.value)
        } finally {
            update(TailscalePhase.Stopped)
        }
    }

    @Test
    fun connectedSnapshotPublishesSelfAddress() = with(TailscaleRuntime) {
        try {
            update(TailscalePhase.Connected)
            updateDevices("""{"selfAddress":"100.64.0.9","devices":[]}""".encodeToByteArray())
            assertEquals("100.64.0.9", state.value.selfAddress)
            assertEquals(0, state.value.devices?.size)
        } finally {
            update(TailscalePhase.Stopped)
        }
    }

    @Test
    fun peerSnapshotSurvivesRepeatedConnectedAndDoesNotSurviveDisconnect() = with(TailscaleRuntime) {
        try {
            update(TailscalePhase.Connecting)
            updateDevices("[]".encodeToByteArray())
            assertNull(state.value.devices)

            update(TailscalePhase.Connected)
            assertNull(state.value.devices)
            updateDevices("[]".encodeToByteArray())
            assertEquals(0, state.value.devices?.size)

            updateDevices(
                """[{"id":"n1","name":"设备🖥","address":"100.64.0.2","dnsName":"peer.ts.net","os":"android","online":null}]"""
                    .encodeToByteArray(),
            )
            update(TailscalePhase.Connected)
            assertEquals(
                TailscaleDevice("n1", "设备🖥", "100.64.0.2", "peer.ts.net", "android", null),
                state.value.devices?.single(),
            )

            update(TailscalePhase.Stopped)
            update(TailscalePhase.Connected)
            assertNull(state.value.devices)
        } finally {
            update(TailscalePhase.Stopped)
        }
    }
}
