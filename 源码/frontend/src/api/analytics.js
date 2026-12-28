import request from '../utils/request'

export function getBehaviorOverviewApi(userId) {
  return request.get('/analytics/behavior/overview', {
    params: userId ? { userId } : {},
    timeout: 60000
  })
}

export function getBehaviorContextsApi(limit = 12, userId) {
  return request.get('/analytics/behavior/contexts', {
    params: userId ? { limit, userId } : { limit },
    timeout: 60000
  })
}
