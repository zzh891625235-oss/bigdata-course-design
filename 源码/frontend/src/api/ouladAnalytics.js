import request from '../utils/request'

/**
 * 课设 OULAD 大数据分析中心 API
 * 数据源：TiDB learning_behavior_log（10,655,280 行真实 OULAD 点击日志）+ 三张官方维表
 */
export function getOuladDashboardApi(params = {}) {
  return request.get('/analytics/oulad/dashboard', {
    params,
    timeout: 60000
  })
}

export function getOuladStudentApi(studentId) {
  return request.get('/analytics/oulad/student', {
    params: { studentId },
    timeout: 60000
  })
}
