/**
 * 多皮肤主题管理
 * - 皮肤具体色值定义在 assets/style.css 的 html[data-skin="..."] 中，本文件负责切换、持久化与预览色板元数据。
 * - 通过 html 上的 data-skin（具体皮肤）与 data-mode（dark / light）驱动全局变量与背景画布联动。
 */
export const SKIN_STORAGE_KEY = 'zhitu_skin'

export const SKINS = [
  {
    id: 'dark-emerald',
    name: '暗夜森绿',
    mode: 'dark',
    desc: '经典信号绿 · 深邃玻璃质感',
    preview: { bg: '#030303', card: '#1a2214', accent: '#8BC34A' }
  },
  {
    id: 'light-mist',
    name: '晨雾灰蓝',
    mode: 'light',
    desc: '柔和浅灰蓝 · 清晰卡片层次',
    preview: { bg: '#e8edf4', card: '#ffffff', accent: '#1E4FA8' }
  },
  {
    id: 'light-warm',
    name: '暖杏米白',
    mode: 'light',
    desc: '温润米杏底 · 赤陶暖棕点缀',
    preview: { bg: '#f1ebe1', card: '#fffcf8', accent: '#C2622B' }
  },
  {
    id: 'light-mint',
    name: '薄荷青雾',
    mode: 'light',
    desc: '清透青雾底 · 松石绿点缀',
    preview: { bg: '#e3efec', card: '#ffffff', accent: '#0D9488' }
  },
  {
    id: 'dark-ocean',
    name: '深海星蓝',
    mode: 'dark',
    desc: '深海军蓝底 · 冰川蓝高光',
    preview: { bg: '#081120', card: '#132239', accent: '#60A5FA' }
  },
  {
    id: 'dark-violet',
    name: '暮山紫夜',
    mode: 'dark',
    desc: '暮夜紫黑底 · 薰衣草紫微光',
    preview: { bg: '#110e1e', card: '#201933', accent: '#A78BFA' }
  }
]

export function getSkinMeta(id) {
  return SKINS.find(s => s.id === id) || SKINS[0]
}

export function applySkin(id, persist = true) {
  const skin = getSkinMeta(id)
  const root = document.documentElement
  root.setAttribute('data-skin', skin.id)
  root.setAttribute('data-mode', skin.mode)
  root.style.colorScheme = skin.mode
  if (persist) {
    try { localStorage.setItem(SKIN_STORAGE_KEY, skin.id) } catch (e) { /* 忽略隐私模式限制 */ }
  }
  window.dispatchEvent(new CustomEvent('skin-change', { detail: { id: skin.id, mode: skin.mode } }))
  return skin
}

export function initSkin() {
  let saved = 'dark-emerald'
  try { saved = localStorage.getItem(SKIN_STORAGE_KEY) || 'dark-emerald' } catch (e) { /* ignore */ }
  return applySkin(saved, false)
}
