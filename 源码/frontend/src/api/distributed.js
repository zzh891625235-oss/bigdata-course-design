import axios from 'axios'
import request from '../utils/request'

export const getDistOverviewApi = () => request.get('/distributed/overview', { timeout: 30000 })
export const getDistSummaryApi = () => request.get('/distributed/summary', { timeout: 15000 })
export const getTidbClusterApi = () => request.get('/distributed/tidb-cluster', { timeout: 20000 })
export const getMongoRsApi = () => request.get('/distributed/mongo-rs', { timeout: 15000 })
export const getContainersApi = () => request.get('/distributed/containers', { timeout: 20000 })
export const getDrillProgressApi = () => request.get('/distributed/drill/progress', { timeout: 10000 })

export const getAiDistStatusApi = () => request.get('/distributed/ai/status', { timeout: 15000 })
export const runAiHealthCheckApi = () => request.post('/distributed/ai/health-check', {}, { timeout: 15000 })
export const getAiEventsApi = (limit = 60) => request.get('/distributed/ai/events', { params: { limit }, timeout: 15000 })

const LONG_T = { timeout: 300000 }
export const runTikvDrillApi = (data) => request.post('/distributed/experiments/tikv-raft', data, LONG_T)
export const runMongoDrillApi = (data) => request.post('/distributed/experiments/mongo-rs', data, LONG_T)
export const runAiDrillApi = (data) => request.post('/distributed/experiments/ai-degradation', data, LONG_T)

export const getExperimentListApi = (type, limit = 50) => request.get('/distributed/experiments', { params: { type, limit }, timeout: 15000 })
export const getExperimentDetailApi = (id) => request.get(`/distributed/experiments/${id}`, { timeout: 20000 })

// 导出跨库完整实验材料（绕过统一 code 拦截器，直接 Blob 下载）
export function downloadExperimentExport(id, type = 'EXPERIMENT') {
  const token = localStorage.getItem('token')
  return axios.get(`/api/distributed/experiments/${id}/export`, {
    responseType: 'blob',
    timeout: 60000,
    headers: token ? { Authorization: `Bearer ${token}` } : {}
  }).then(resp => {
    const url = URL.createObjectURL(new Blob([resp.data], { type: 'application/json;charset=utf-8' }))
    const a = document.createElement('a')
    a.href = url
    a.download = `分布式实验-${type}-${id}.json`
    a.click()
    setTimeout(() => URL.revokeObjectURL(url), 3000)
  })
}
