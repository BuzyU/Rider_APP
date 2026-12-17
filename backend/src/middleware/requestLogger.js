'use strict'

/**
 * requestLogger – HTTP Request Logger (V3-6)
 *
 * Logs method, path, and requestId.
 * Never logs raw auth tokens or sensitive request bodies.
 */
module.exports = (req, res, next) => {
    const isDebug = process.env.DEBUG_HTTP_LOGGING === 'true'
    const isProd = process.env.NODE_ENV === 'production'
    const reqId = req.id || req.requestId || '-'

    const rawUrl = req.originalUrl || req.url || '/'
    const safePath = rawUrl.split('?')[0]

    if (isDebug) {
        const sanitizedHeaders = { ...req.headers }
        for (const sensitiveHeader of ['authorization', 'cookie', 'x-diag-admin-key']) {
            if (sanitizedHeaders[sensitiveHeader]) {
                sanitizedHeaders[sensitiveHeader] = '[REDACTED]'
            }
        }
        console.log(`[HTTP DEBUG] [${reqId}] ${req.method} ${safePath}`, {
            headers: sanitizedHeaders,
            bodyKeys: req.body && typeof req.body === 'object' ? Object.keys(req.body) : undefined
        })
    } else if (!isProd) {
        console.log(`[HTTP] [${reqId}] ${req.method} ${safePath}`)
    }

    next()
}
