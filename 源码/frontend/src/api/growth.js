import request from '../utils/request'

export function getArchiveApi() {
  return request.get('/growth/archive')
}

export function addGrowthRecordApi(data) {
  return request.post('/growth/record', data)
}

export const getCrossSummaryApi = () => request.get('/growth/cross-summary', { timeout: 60000 })
export const generateArchiveSnapshotApi = () => request.post('/growth/archive-snapshot', {}, { timeout: 120000 })
export const getArchiveVersionsApi = () => request.get('/growth/archive-versions')
export const getArchiveVersionApi = (version) => request.get(`/growth/archive-versions/${version}`)
export const compareArchiveVersionsApi = (from, to) => request.get('/growth/archive-compare', { params: { from, to } })
