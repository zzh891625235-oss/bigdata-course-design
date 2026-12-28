import request from '../utils/request'

const T = { timeout: 180000 }

export const runBatchWriteApi = (data) => request.post('/storage/bench/batch-write', data, T)
export const runReadTestApi = (data) => request.post('/storage/bench/read-test', data, T)
export const runConcurrencySuiteApi = (data) => request.post('/storage/bench/concurrency-suite', data, T)
export const runHotspotSuiteApi = (data) => request.post('/storage/bench/hotspot-suite', data, T)
export const runBigDocApi = (data) => request.post('/storage/bench/bigdoc', data, T)
export const getBenchSpaceApi = () => request.get('/storage/bench/space', { timeout: 60000 })
export const getBenchHistoryApi = () => request.get('/storage/bench/history')
export const cleanupBenchApi = () => request.post('/storage/bench/cleanup', {}, { timeout: 60000 })
