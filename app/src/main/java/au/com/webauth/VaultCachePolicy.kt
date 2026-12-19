package au.com.webauth

/**
 * Pure cache updates that must stay consistent with confirmed vault operations.
 * Keeping the list transformation separate makes the deletion rule testable.
 */
object VaultCachePolicy {
    /** After a confirmed server delete, the item must not remain in the local cache. */
    fun withoutItem(items: List<VaultItem>, itemId: String): List<VaultItem> =
        items.filterNot { it.id == itemId }
}
