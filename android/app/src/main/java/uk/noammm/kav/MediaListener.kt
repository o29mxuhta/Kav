package uk.noammm.kav

import android.service.notification.NotificationListenerService

/**
 * Empty on purpose. Android lets an app list other apps' media sessions only when it has notification access, and
 * that access is granted per service. The Media extension asks the system for the sessions with this component and
 * does nothing else here; no notification is read or kept.
 */
class MediaListener : NotificationListenerService()
