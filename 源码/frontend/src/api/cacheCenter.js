import request from '../utils/request'

export const getCacheOverviewApi = (refresh = false) => request.get('/cache/overview', { params: { refresh }, timeout: 60000 })
export const getCacheConnectionApi = () => request.get('/cache/connection', { timeout: 20000 })
export const getCacheStatsApi = () => request.get('/cache/stats', { timeout: 15000 })
export const resetCacheStatsApi = () => request.post('/cache/stats/reset', {}, { timeout: 15000 })

export const getHotCoursesApi = (refresh = false) => request.get('/cache/hot-courses', { params: { refresh }, timeout: 60000 })
export const touchHotCourseApi = (courseId, courseName) => request.post(`/cache/hot-courses/${courseId}/touch`, null, { params: { courseName }, timeout: 15000 })

export const getProfileCacheApi = (userId) => request.get(`/cache/profile/${userId}`, { timeout: 30000 })
export const warmProfileCacheApi = (userId) => request.post(`/cache/profile/${userId}/warm`, {}, { timeout: 30000 })

export const getDurationRankCacheApi = (refresh = false) => request.get('/cache/duration-rank', { params: { refresh }, timeout: 60000 })
export const refreshDurationRankApi = () => request.post('/cache/duration-rank/refresh', {}, { timeout: 60000 })

export const getCourseCacheApi = (courseId) => request.get(`/cache/course/${courseId}`, { timeout: 20000 })
export const getBehaviorPreviewCacheApi = (userId) => request.get('/cache/behavior-preview', { params: userId ? { userId } : {}, timeout: 20000 })
export const getCacheCompareApi = (rounds = 3, userId) => request.get('/cache/compare', { params: { rounds, ...(userId ? { userId } : {}) }, timeout: 120000 })
export const evictBehaviorCacheApi = (userId) => request.post('/cache/evict-behavior', null, { params: userId ? { userId } : {}, timeout: 15000 })

export const clearCacheApi = () => request.post('/cache/clear', {}, { timeout: 30000 })
export const refreshCacheApi = () => request.post('/cache/refresh', {}, { timeout: 60000 })
