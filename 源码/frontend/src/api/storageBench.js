import axios from 'axios'
import request from '../utils/request'

const T = { timeout: 180000 }

export const runBatchWriteApi = (data) => request.post('/storage/bench/batch-write', data, T)
export const runReadTestApi = (data) => request.post('/storage/bench/read-test', data, T)
export const runConcurrencySuiteApi = (data) => request.post('/storage/bench/concurrency-suite', data, T)
export const runHotspotSuiteApi = (data) => request.post('/storage/bench/hotspot-suite', data, T)
export const runBigDocApi = (data) => request.post('/storage/bench/bigdoc', data, T)
export const runRedisBenchApi = (data) => request.post('/storage/bench/redis', data, T)
export const getBenchSpaceApi = () => request.get('/storage/bench/space', { timeout: 60000 })
export const getBenchHistoryApi = () => request.get('/storage/bench/history', { timeout: 30000 })
export const getBenchHistoryDetailApi = (id) => request.get(`/storage/bench/history/${id}`, { timeout: 30000 })
export const cleanupBenchApi = () => request.post('/storage/bench/cleanup', {}, { timeout: 60000 })

export function downloadBenchExport(format = 'csv') {
  const token = localStorage.getItem('token')
  return axios.get('/api/storage/bench/history/export', {
    params: { format },
    responseType: 'blob',
    timeout: 60000,
    headers: token ? { Authorization: `Bearer ${token}` } : {}
  }).then(resp => {
    const url = URL.createObjectURL(new Blob([resp.data]))
    const a = document.createElement('a')
    a.href = url
    a.download = format === 'json' ? 'storage-bench-history.json' : 'storage-bench-history.csv'
    a.click()
    setTimeout(() => URL.revokeObjectURL(url), 3000)
  })
}
