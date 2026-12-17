package com.kinodaran.vast.core

import java.net.URI
import java.net.URISyntaxException

private const val MAX_PORT = 65_535

/**
 * One `<Verification>` from `<AdVerifications>` (§3.17): a measurement vendor
 * asking to observe this ad.
 *
 * The SDK parses these and hands them over; it never executes them. Running
 * verification code means the IAB Open Measurement SDK, which is licensed
 * separately and lives outside this library — so what belongs here is the
 * description of what was asked for, and enough detail to report honestly when
 * nothing runs it.
 */
public data class VastVerification(
    /** `<Verification vendor>`. Absent on responses that predate the attribute. */
    val vendor: String?,
    val resources: List<Resource>,
    /** `<VerificationParameters>` — opaque to everyone but the vendor. */
    val parameters: String? = null,
    /**
     * `<Tracking event="verificationNotExecuted">`. Owed when the vendor's code
     * does not run, so the vendor can tell "unmeasured" from "unserved".
     */
    val notExecutedTrackers: List<String> = emptyList(),
) {

    /**
     * The resource an Open Measurement integration can actually use.
     *
     * `null` means nothing here is executable by an OMID host — an
     * `<ExecutableResource>`, or a JavaScript resource for some other framework.
     * Prefer browser resources for integrations using an Android WebView (§3.17.1).
     */
    val omidResource: Resource?
        get() = resources.filter { it.kind == Resource.Kind.JAVA_SCRIPT && it.isOmid && it.secureUrl }.minByOrNull { it.browserOptional }

    /** One `<JavaScriptResource>` or `<ExecutableResource>`. */
    public data class Resource(
        val kind: Kind,
        val url: String,
        /** `omid` for Open Measurement. Other values exist and are not ours. */
        val apiFramework: String? = null,
        /**
         * `<JavaScriptResource browserOptional>`: whether the script can run
         * outside a browser context. Defaults to false per §3.17.
         */
        val browserOptional: Boolean = false,
        /** `<ExecutableResource type>`, e.g. a platform identifier. */
        val type: String? = null,
    ) {
        /** Ad servers are inconsistent about the case of `omid`. */
        val isOmid: Boolean get() = apiFramework?.lowercase() == "omid"

        internal val secureUrl: Boolean get() = try {
            val uri = URI(url)
            uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank() && uri.rawUserInfo == null &&
                (uri.port == -1 || uri.port in 1..MAX_PORT)
        } catch (_: URISyntaxException) {
            false
        }

        public enum class Kind {
            JAVA_SCRIPT,

            /**
             * Native vendor code. Nothing in this SDK can run one; it is modelled
             * so the reason reported back is the true one.
             */
            EXECUTABLE,
        }
    }

    /**
     * Why a vendor's code did not run, as the values §3.17 defines for the
     * `verificationNotExecuted` tracker's `[REASON]` macro.
     */
    public enum class NotExecutedReason(public val code: Int) {
        /**
         * No resource this host could ever execute — executable-only, or a
         * JavaScript resource for a framework other than OMID.
         */
        RESOURCE_NOT_SUPPORTED(2),

        /**
         * A usable resource that failed to load or timed out. Only whoever tried
         * to load it knows this, so the SDK never reports it on its own.
         */
        RESOURCE_LOAD_ERROR(3),

        /**
         * A usable resource that nothing was asked to run — no measurement
         * integration is configured.
         */
        NOT_EXECUTED(2),

        /** The publisher explicitly refused the resource. */
        RESOURCE_REJECTED(1),
    }
}
