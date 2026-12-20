package hu.alb1.bottle.sync

import android.companion.AssociationInfo
import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent
import android.util.Log
import hu.alb1.bottle.BottleApplication
import kotlinx.coroutines.launch

/**
 * CompanionDeviceService listener for associated LARQ bottles.
 *
 * Note: LARQ caps advertise using a Resolvable Private Address (RPA) without bonding, so
 * MAC-based CDM presence may stop firing after an address rotation; [SyncWorker] serves as
 * the reliable name-filtered fallback. Whenever the MAC is stable/bonded, this wakes sync
 * immediately with zero polling.
 */
class BottleCompanionService : CompanionDeviceService() {

    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        super.onDevicePresenceEvent(event)
        Log.i(TAG, "Companion presence event=${event.event} associationId=${event.associationId}")
        if (event.event == DevicePresenceEvent.EVENT_BLE_APPEARED) {
            triggerSyncForAssociation(event.associationId)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        Log.i(TAG, "Companion device appeared: id=${associationInfo.id} name=${associationInfo.displayName}")
        triggerSyncForAssociation(associationInfo.id)
    }

    private fun triggerSyncForAssociation(associationId: Int) {
        val container = (applicationContext as? BottleApplication)?.container ?: return
        container.appScope.launch {
            val bottle = container.database.bottleDao().getByAssociationId(associationId)
            if (bottle != null) {
                container.syncCoordinator.syncBottle(
                    bleName = bottle.bleName,
                    isBackground = true,
                )
            }
        }
    }

    companion object {
        private const val TAG = "BottleCompanionService"
    }
}
