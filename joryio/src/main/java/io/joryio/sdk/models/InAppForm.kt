package io.joryio.sdk.models

import com.google.gson.annotations.SerializedName

// ── Forms inside messages (landing pages phase C, 2026-09-26) ──────────────

/**
 * What the SDK posts when a form inside a message is submitted: the values
 * as the message serialised them (strings, or lists for checkbox groups),
 * with THIS SDK's identity so the backend writes them to the right person.
 */
internal data class InAppFormSubmitRequest(
    @SerializedName("campaignId")
    val campaignId: String,

    @SerializedName("userId")
    val userId: String?,

    @SerializedName("anonymousId")
    val anonymousId: String,

    /** The form token served with the message; Gson omits it when null (an older server). */
    @SerializedName("formToken")
    val formToken: String? = null,

    @SerializedName("values")
    val values: Map<String, Any?>,
)

/** The server's verdict, handed back to the message runtime as it is. */
internal data class InAppFormSubmitResponse(
    @SerializedName("ok")
    val ok: Boolean,

    @SerializedName("message")
    val message: String? = null,

    @SerializedName("redirect")
    val redirect: String? = null,

    @SerializedName("errors")
    val errors: List<String>? = null,

    /**
     * Why the server refused the form before reading its values, when it did:
     * form_token_invalid, form_token_expired, form_token_required,
     * form_changed or form_token_used (BACKLOG D371 item 4).
     */
    @SerializedName("reason")
    val reason: String? = null,
)

// ── Game blocks (BACKLOG D586) ──────────────────────────────────────────────

/**
 * A play of a message's game block: the server draws the prize. The
 * campaign, variant and person are the DELIVERY TOKEN's (the message the
 * server served); the identity fields are there for SDK Authentication.
 */
internal data class InAppGamePlayRequest(
    @SerializedName("deliveryToken")
    val deliveryToken: String,

    @SerializedName("gameId")
    val gameId: String,

    /** One per message document: a retry of the same play answers the same prize. */
    @SerializedName("playId")
    val playId: String,

    /**
     * For logs only (the token names what is played). A placement item's play
     * leaves it out (null, omitted): its id is not always a campaign id - a
     * journey item's is longer than the route takes - exactly as the web SDK's
     * placement frame does.
     */
    @SerializedName("campaignId")
    val campaignId: String?,

    @SerializedName("userId")
    val userId: String?,

    @SerializedName("anonymousId")
    val anonymousId: String,
)

/** The server's draw, handed to the message's runtime as is. */
internal data class InAppGamePlayResponse(
    @SerializedName("ok")
    val ok: Boolean,

    @SerializedName("playId")
    val playId: String? = null,

    @SerializedName("prizeId")
    val prizeId: String? = null,

    /** The prize's index: the segment the wheel stops on. */
    @SerializedName("segment")
    val segment: Int? = null,

    @SerializedName("win")
    val win: Boolean? = null,

    @SerializedName("code")
    val code: String? = null,

    @SerializedName("alreadyPlayed")
    val alreadyPlayed: Boolean? = null,

    /** sold_out, play_id_taken, not_available, expired, busy, invalid; network and unavailable on the device. */
    @SerializedName("reason")
    val reason: String? = null,

    @SerializedName("message")
    val message: String? = null,
)
