/**
 * 采购入库统一税率计算（固定 3%，含税总额 = 货款金额 × 1.03）。
 * 逐单先按两位小数算税费再与货款相加，确保页面展示与后端账务分毫不差。
 */
export const PURCHASE_TAX_RATE = 0.03

export function calcPurchaseTax(baseAmount: number | string | null | undefined): number {
  const base = Number(baseAmount || 0)
  if (!Number.isFinite(base)) return 0
  return Number((base * PURCHASE_TAX_RATE).toFixed(2))
}

export function calcPurchaseGross(baseAmount: number | string | null | undefined): number {
  const base = Number(baseAmount || 0)
  if (!Number.isFinite(base)) return 0
  return Number((base + calcPurchaseTax(base)).toFixed(2))
}
