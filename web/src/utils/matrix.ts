/**
 * The nine roles of the 职责矩阵, in the spec order both pages render. The `role` value is the
 * backend contract (`SubsystemRole`); `label` is the Chinese display name. Kept in one place so
 * the matrix page and the subsystem detail block cannot drift.
 */
export const MATRIX_ROLES = [
  { role: 'PM', label: '项管' },
  { role: 'PRODUCT', label: '产品' },
  { role: 'DEV_LEAD', label: '研发负责人' },
  { role: 'DEV', label: '研发' },
  { role: 'TEST', label: '测试' },
  { role: 'OPS_LEAD', label: '运维部门经理' },
  { role: 'OPS_MASTER', label: '运维组长' },
  { role: 'PRIMARY_OPS', label: '主运维' },
  { role: 'BACKUP_OPS', label: '备运维' }
] as const

export type MatrixRoleName = (typeof MATRIX_ROLES)[number]['role']
