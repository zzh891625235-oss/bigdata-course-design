import request from '../utils/request'

export function getBehaviorOverviewApi(paramsOrUserId) {
  let params = {}
  if (paramsOrUserId && typeof paramsOrUserId === 'object') {
    Object.keys(paramsOrUserId).forEach(k => {
      const v = paramsOrUserId[k]
      if (v !== null && v !== undefined && v !== '' && v !== 'ALL') params[k] = v
    })
  } else if (paramsOrUserId) {
    params.userId = paramsOrUserId
  }
  return request.get('/analytics/behavior/overview', { params, timeout: 60000 })
}

export function getBehaviorContextsApi(limit = 12, userId, skip = 0, eventType = null, filters = {}) {
  const params = { limit, skip, courseId:filters.courseId||undefined,startDate:filters.startDate||undefined,endDate:filters.endDate||undefined }
  if (userId) params.userId = userId
  if (eventType && eventType !== 'ALL') params.eventType = eventType
  return request.get('/analytics/behavior/contexts', { params, timeout: 60000 })
}
