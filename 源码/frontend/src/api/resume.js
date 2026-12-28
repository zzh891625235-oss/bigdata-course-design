import request from '../utils/request'

const AI_TIMEOUT = 120000

export function generateResumeApi() {
  return request.post('/ai/generate-resume', null, { timeout: AI_TIMEOUT })
}

export function getResumeApi() {
  return request.get('/resume')
}

/** 保存在线编辑后的简历（PUT /resume，后端按白名单清洗字段） */
export function saveResumeApi(data) {
  return request.put('/resume', data)
}

/** 获取简历历史版本列表 */
export function getResumeVersionsApi() {
  return request.get('/resume/versions')
}

/** 查看指定版本简历 */
export function getResumeVersionApi(version) {
  return request.get(`/resume/versions/${version}`)
}
