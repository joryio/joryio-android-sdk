package io.joryio.sdk.messaging

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * An in-app `event` trigger's property conditions (the editor's "Property
 * conditions"): the same cases as the web SDK's inapp-trigger-conditions.spec.ts.
 */
class InAppTriggerConditionsTest {
    private val cartOver150 = mapOf(
        "type" to "event",
        "event" to "Product Added",
        "conditions" to listOf(mapOf("property" to "cart_value", "operator" to "gte", "value" to 150.0)),
    )

    @Test
    fun allConditionsMustHold() {
        assertTrue(inAppTriggerFilterMatches(cartOver150, mapOf("cart_value" to 150)))
        assertTrue(inAppTriggerFilterMatches(cartOver150, mapOf("cart_value" to "199.5")))
        assertFalse(inAppTriggerFilterMatches(cartOver150, mapOf("cart_value" to 149.99)))
        assertFalse(inAppTriggerFilterMatches(cartOver150, emptyMap()))
        val two = cartOver150 + ("conditions" to listOf(
            mapOf("property" to "cart_value", "operator" to "gte", "value" to 150.0),
            mapOf("property" to "currency", "operator" to "eq", "value" to "ILS"),
        ))
        assertTrue(inAppTriggerFilterMatches(two, mapOf("cart_value" to 200, "currency" to "ILS")))
        assertFalse(inAppTriggerFilterMatches(two, mapOf("cart_value" to 200, "currency" to "EUR")))
    }

    @Test
    fun operatorsAndFailingClosed() {
        assertTrue(inAppConditionHolds("lte", 3, "3"))
        assertTrue(inAppConditionHolds("eq", 150, 150.0))
        assertTrue(inAppConditionHolds("not_contains", "abc", "x"))
        assertTrue(inAppConditionHolds("not_exists", null, null))
        assertFalse(inAppConditionHolds("gt", null, 1))
        assertFalse(inAppConditionHolds("between", 1, 1))
        assertTrue(inAppTriggerFilterMatches(mapOf("type" to "event"), mapOf("x" to 1)))
        val nested = mapOf("type" to "event", "conditions" to listOf(mapOf("property" to "cart.total", "operator" to "gt", "value" to 1)))
        assertTrue(inAppTriggerFilterMatches(nested, mapOf("cart" to mapOf("total" to 2))))
    }
}
