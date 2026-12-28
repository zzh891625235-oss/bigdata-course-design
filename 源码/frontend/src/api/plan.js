import request from '../utils/request'

const AI_TIMEOUT = 120000

/** 生成规划（默认四年规划，可传 planType：FOUR_YEAR/WEEK/MONTH/WEAK/COMPETITION） */
export function generatePlanApi(planType = 'FOUR_YEAR') {
  return request.post('/ai/generate-plan', { planType }, { timeout: AI_TIMEOUT })
}

export function getPlanApi() {
  return request.get('/plan/four-year')
}

export function getLatestPlanApi(planType = 'FOUR_YEAR') {
  return request.get('/plan/latest', { params: { planType } })
}

export function getPlanVersionsApi(planType = 'FOUR_YEAR') {
  return request.get('/plan/versions', { params: { planType } })
}

export function getPlanVersionApi(version, planType = 'FOUR_YEAR') {
  return request.get(`/plan/versions/${version}`, { params: { planType } })
}

export function submitPlanFeedbackApi(data) {
  return request.post('/plan/feedback', data, { timeout: 30000 })
}

export function comparePlanVersionsApi(planType, from, to) {
  return request.get('/plan/compare', { params: { planType, from, to }, timeout: 30000 })
}

export function getBehaviorInsightApi() {
  return request.get('/plan/behavior-insight', { timeout: 30000 })
}
