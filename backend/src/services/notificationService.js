const admin = require('../config/firebaseAdmin')
const prisma = require('../db')

class NotificationService {
    async sendToUser(userId, payload) {
        try {
            const tokens = await prisma.deviceToken.findMany({
                where: { userId },
                select: { token: true }
            })
            if (tokens.length === 0) return { sentCount: 0, failureCount: 0, tokenCount: 0 }

            const messages = new Array(tokens.length)
            for (let i = 0; i < tokens.length; i++) {
                messages[i] = {
                    token: tokens[i].token,
                    data: payload.data,
                    ...(payload.notification ? { notification: payload.notification } : {}),
                    android: {
                        priority: payload.android?.priority || 'high',
                        ...(payload.android?.ttl !== undefined ? { ttl: payload.android.ttl } : {}),
                        ...(payload.android?.collapseKey ? { collapseKey: payload.android.collapseKey } : {}),
                        ...(payload.notification ? {
                            notification: {
                                channelId: payload.data?.channelId || 'CHANNEL_CONVOY',
                                priority: 'high',
                                defaultSound: true
                            }
                        } : {})
                    }
                }
            }

            const response = await admin.messaging().sendEach(messages)

            const staleTokens = []
            for (let i = 0; i < response.responses.length; i++) {
                const r = response.responses[i]
                if (!r.success && r.error) {
                    const code = r.error.code ?? ''
                    if (
                        code === 'messaging/registration-token-not-registered' ||
                        code === 'messaging/invalid-registration-token'
                    ) {
                        staleTokens.push(messages[i].token)
                    }
                }
            }

            if (staleTokens.length > 0) {
                await prisma.deviceToken.deleteMany({
                    where: { token: { in: staleTokens } }
                })
            }

            return {
                sentCount: response.successCount || 0,
                failureCount: response.failureCount || 0,
                tokenCount: tokens.length
            }
        } catch (error) {
            console.error('FCM sendToUser error:', error.message)
            return { sentCount: 0, failureCount: 1, tokenCount: 0, error: error.message }
        }
    }

    async sendRideInvite(inviterHandle, inviteeId, roomName, senderCallsign = null, inviteId = null, roomId = null) {
        const displayName = senderCallsign || inviterHandle
        // Data-only high-priority FCM message so Android FcmService.onMessageReceived()
        // ALWAYS runs in foreground, background, and killed states to update the live inbox
        // and display a localized local notification with deep-link PendingIntent.
        await this.sendToUser(inviteeId, {
            data: {
                type: 'RIDE_INVITE',
                title: 'Ride invite',
                body: `${displayName} invited you to join ${roomName}`,
                inviterHandle: String(inviterHandle),
                senderCallsign: String(displayName),
                senderName: String(displayName),
                callsign: String(displayName),
                roomName: String(roomName),
                convoyName: String(roomName),
                ...(roomId ? { roomId: String(roomId) } : {}),
                ...(inviteId ? { inviteId: String(inviteId) } : {}),
                channelId: 'CHANNEL_CONVOY'
            },
            android: {
                priority: 'high'
            }
        })
    }

    async sendConvoyEnded(userIds, roomName, roomId = '') {
        if (!Array.isArray(userIds) || userIds.length === 0) return { sentCount: 0 }
        // Data-only high-priority FCM so Android FcmService.onMessageReceived() always runs
        // in foreground, background, and killed states to clear ActiveRideRepository and notify.
        const payload = {
            data: {
                type: 'CONVOY_ENDED',
                title: 'Ride ended',
                body: `${roomName} was ended by the host`,
                roomId: String(roomId || ''),
                roomName: String(roomName || ''),
                convoyName: String(roomName || ''),
                channelId: 'CHANNEL_CONVOY'
            },
            android: {
                priority: 'high'
            }
        }
        await Promise.allSettled(userIds.map(uid => this.sendToUser(uid, payload)))
    }

    async sendInviteAccepted(riderName, inviterId, roomName, riderCallsign = null, extra = {}) {
        const displayName = riderCallsign || riderName
        // Data-only high-priority FCM so FcmService.onMessageReceived() always updates live
        // lobby state even when the app is backgrounded/killed (WP-20).
        await this.sendToUser(inviterId, {
            data: {
                type: 'INVITE_ACCEPTED',
                title: 'Invite accepted',
                body: `${displayName} joined ${roomName}`,
                inviteId: String(extra.inviteId || ''),
                roomId: String(extra.roomId || ''),
                riderName: String(displayName),
                callsign: String(displayName),
                roomName: String(roomName),
                channelId: 'CHANNEL_CONVOY'
            },
            android: {
                priority: 'high'
            }
        })
    }

    async sendEmergencyAlert(userIds, alertType, lat, lng, senderId = '', senderName = '', roomName = '', alertId = '') {
        if (!Array.isArray(userIds) || userIds.length === 0) {
            return { sent: false, recipientsCount: 0, delivered: 0, undeliverable: 0, reason: 'NO_RECIPIENTS' }
        }
        // Data-only high-priority FCM so Android FcmService.onMessageReceived() always runs
        // in background/killed states to trigger full-screen EmergencyAlertActivity + alarm sound.
        const payload = {
            data: {
                type: 'EMERGENCY',
                title: 'EMERGENCY SOS',
                body: `${senderName || 'A rider'} sent an emergency SOS alert!`,
                alertId: String(alertId || ''),
                alertType: String(alertType),
                lat: String(lat ?? ''),
                lng: String(lng ?? ''),
                senderId: String(senderId ?? ''),
                senderName: String(senderName ?? ''),
                callsign: String(senderName ?? ''),
                roomName: String(roomName ?? ''),
                channelId: 'CHANNEL_EMERGENCY'
            },
            android: {
                priority: 'high',
                ttl: 60 * 1000,
                collapseKey: alertId ? `emergency_${alertId}` : `emergency_${senderId}`
            }
        }
        const results = await Promise.allSettled(
            userIds.map(uid => this.sendToUser(uid, payload))
        )

        let delivered = 0
        let undeliverable = 0
        for (const res of results) {
            if (res.status === 'fulfilled' && res.value) {
                delivered += (res.value.sentCount || 0)
                undeliverable += (res.value.failureCount || (res.value.tokenCount === 0 ? 1 : 0))
            } else {
                undeliverable += 1
            }
        }

        return {
            sent: delivered > 0 || userIds.length > 0,
            recipientsCount: userIds.length,
            delivered,
            undeliverable
        }
    }

    async sendEmergencyCancelled(userIds, roomName = '', alertId = '', senderName = '', reason = 'FALSE_ALARM') {
        if (!Array.isArray(userIds) || userIds.length === 0) {
            return { sent: false, recipientsCount: 0 }
        }
        const payload = {
            data: {
                type: 'EMERGENCY_CANCELLED',
                title: 'SOS Cancelled',
                body: `${senderName || 'A rider'} marked themselves safe.`,
                alertId: String(alertId || ''),
                roomName: String(roomName || ''),
                senderName: String(senderName || ''),
                reason: String(reason || 'FALSE_ALARM'),
                channelId: 'CHANNEL_EMERGENCY'
            },
            android: {
                priority: 'high'
            }
        }
        await Promise.allSettled(userIds.map(uid => this.sendToUser(uid, payload)))
        return { sent: true, recipientsCount: userIds.length }
    }
}

module.exports = new NotificationService()
