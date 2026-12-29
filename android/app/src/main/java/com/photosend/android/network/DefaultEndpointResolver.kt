package com.photosend.android.network

import com.photosend.android.model.EndpointResolver
import com.photosend.android.model.Target
import com.photosend.android.protocol.ReceiverTransport
import kotlinx.coroutines.CancellationException
import java.io.IOException

/**
 * Probes the target's LAN host with a strict 2-second timeout and falls back to the
 * configured Tailscale host on any [IOException] (timeout, connection refused, etc.).
 *
 * [DisallowedHostException] is never swallowed.
 */
class DefaultEndpointResolver(
    private val transport: ReceiverTransport,
    private val lanTimeoutMs: Long = DEFAULT_LAN_TIMEOUT_MS,
    private val tailscaleTimeoutMs: Long = DEFAULT_TAILSCALE_TIMEOUT_MS,
) : EndpointResolver {

    override suspend fun resolveReachableBaseUrl(target: Target): String {
        val lanBaseUrl = PrivateNetworkGuard.buildBaseUrl(target.lanHost, target.port)
        val lanError: IOException = try {
            transport.health(lanBaseUrl, timeoutMs = lanTimeoutMs)
            return lanBaseUrl
        } catch (e: DisallowedHostException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            e
        }

        val tailscaleHost = target.tailscaleHost?.trim()
        if (tailscaleHost.isNullOrEmpty()) {
            throw lanError
        }

        val tailscaleBaseUrl = PrivateNetworkGuard.buildBaseUrl(tailscaleHost, target.port)
        transport.health(tailscaleBaseUrl, timeoutMs = tailscaleTimeoutMs)
        return tailscaleBaseUrl
    }

    companion object {
        const val DEFAULT_LAN_TIMEOUT_MS = 2_000L
        const val DEFAULT_TAILSCALE_TIMEOUT_MS = 5_000L
    }
}
