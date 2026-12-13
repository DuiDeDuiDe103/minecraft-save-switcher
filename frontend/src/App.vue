<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue';
import {
  Archive,
  ArrowUp,
  Backpack,
  CheckCircle2,
  ChevronDown,
  ChevronUp,
  Compass,
  Copy,
  Download,
  Folder,
  FolderOpen,
  Gamepad2,
  HardDrive,
  Heart,
  History,
  Loader2,
  PackageCheck,
  Power,
  RefreshCw,
  RotateCcw,
  Search,
  Send,
  ShieldAlert,
  Sparkles,
  UserCheck,
  Users,
  X,
} from 'lucide-vue-next';
import { api } from './api';
import BlockyAvatar from './components/BlockyAvatar.vue';
import type {
  EnvScanDto,
  ExportZipResultDto,
  FsEntryDto,
  InspectResultDto,
  PlayerSummaryDto,
} from './types';

// ======================== 类型与常量 ========================

interface ToastItem {
  id: number;
  kind: 'ok' | 'err';
  text: string;
}

const GAME_MODES: Record<number, string> = {
  0: '生存模式',
  1: '创造模式',
  2: '冒险模式',
  3: '旁观模式',
};

// ======================== 工具函数 ========================

function shortItemName(id: string): string {
  const idx = id.indexOf(':');
  return idx >= 0 ? id.slice(idx + 1) : id;
}

function formatBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
}

// ======================== 核心响应式状态 ========================

// 本地环境扫描结果（本机账号、MC 实例、发现的存档）
const env = ref<EnvScanDto | null>(null);
// 路径输入框绑定值
const pathInput = ref('');
// 当前检查结果（可能是压缩包，也可能是已解析的存档详情）
const inspectResult = ref<InspectResultDto | null>(null);
// 全局操作加载状态与扫描状态
const busy = ref(false);
const scanning = ref(false);
// 右下角消息提示列表
const toasts = ref<ToastItem[]>([]);
// 记录每个玩家卡片的“物品预览”是否展开
const expandedInv = ref<Record<string, boolean>>({});

// ======================== 压缩包解压表单状态 ========================

const extractFolderName = ref('');
const extractTargetDir = ref('');

// ======================== 各类弹窗状态 ========================

// 1. 磁盘浏览器弹窗
const showBrowser = ref(false);
const fsCurrentPath = ref('');
const fsParentPath = ref('');
const fsEntries = ref<FsEntryDto[]>([]);

// 2. 本地环境扫描结果弹窗
const showScanModal = ref(false);

// 3. 打包导出分享 .zip 弹窗
const showExportModal = ref(false);
const exportMode = ref<'universal' | 'player'>('universal');
const exportTargetUuid = ref('');
const exportOutputDir = ref('');
const exportResult = ref<ExportZipResultDto | null>(null);

// 4. 部署到游戏版本 saves 目录弹窗
const showDeployModal = ref(false);
const deployTargetSavesDir = ref('');
const deployFolderName = ref('');
const deployOverwrite = ref(false);

// 5. 自动备份记录弹窗
const showBackupsModal = ref(false);

// 头像展示视角（3D 立体 / 2D 正脸），自动记忆在本地浏览器
const avatarStyle = ref<'3d' | '2d'>(
  localStorage.getItem('mc_avatar_style') === '2d' ? '2d' : '3d'
);
watch(avatarStyle, (val) => {
  localStorage.setItem('mc_avatar_style', val);
});

// ======================== 计算属性 ========================

// 当前已加载的存档信息（若未加载或当前选中为压缩包则为 null）
const save = computed(() => inspectResult.value?.save ?? null);

// 优先从当前存档取本机账号，其次从环境扫描结果取
const activeLocalAccount = computed(
  () => save.value?.localAccount ?? env.value?.localAccount ?? null
);

// 在当前存档的 playerdata 中查找本机登录账号对应的玩家记录
const localPlayerInSave = computed<PlayerSummaryDto | null>(() => {
  if (!save.value) return null;
  return save.value.players.find((p) => p.isLocalUser) ?? null;
});

// 用于决定顶部房主绑定状态横幅的颜色样式
const hostStatusType = computed(() => {
  if (!save.value || !save.value.hasHostPlayer) return 'is-universal';
  return save.value.hostPlayer?.isLocalUser ? 'is-local' : 'is-other';
});

// 过滤掉已在“最近打开”中出现的扫描存档，避免快捷栏重复展示
const extraDiscoveredSaves = computed(() => {
  if (!env.value) return [];
  const recentSet = new Set(env.value.recentSaves.map((r) => r.path.toLowerCase()));
  return env.value.discoveredSaves
    .filter((d) => !recentSet.has(d.path.toLowerCase()))
    .slice(0, 5);
});

// ======================== 业务操作方法 ========================

function pushToast(kind: 'ok' | 'err', text: string) {
  const id = Date.now() + Math.floor(Math.random() * 1000);
  toasts.value.push({ id, kind, text });
  setTimeout(() => {
    toasts.value = toasts.value.filter((t) => t.id !== id);
  }, 5000);
}

// 扫描本机 .minecraft 版本、本地登录账号及存档/压缩包
async function refreshEnv(openDrawer = false) {
  scanning.value = true;
  try {
    const data = await api.scanEnv();
    env.value = data;
    if (data.instances.length > 0 && !deployTargetSavesDir.value) {
      deployTargetSavesDir.value = data.instances[0].savesPath;
    }
    if (openDrawer) {
      showScanModal.value = true;
    }
  } catch (e) {
    pushToast('err', e instanceof Error ? e.message : '扫描本地环境失败');
  } finally {
    scanning.value = false;
  }
}

// 加载指定路径（支持存档文件夹或 .rar / .zip / .7z 压缩包）
async function loadPath(targetPath: string, silent = false) {
  const trimmed = targetPath.trim();
  if (!trimmed) {
    if (!silent) pushToast('err', '请输入或选择一个存档目录 / 压缩包路径');
    return false;
  }
  busy.value = true;
  try {
    const res = await api.inspectPath(trimmed);
    inspectResult.value = res;
    pathInput.value = trimmed;
    if (res.isArchive) {
      extractFolderName.value = res.suggestedName || 'mc-save';
      extractTargetDir.value = res.suggestedTargetDir || '';
      if (!silent) pushToast('ok', '已识别为存档压缩包，请确认解压位置');
    } else if (res.save) {
      deployFolderName.value = res.save.folderName;
      if (res.save.players.length > 0) {
        exportTargetUuid.value = res.save.hostPlayer?.uuid || res.save.players[0].uuid;
      }
      localStorage.setItem('mc_last_save_path', res.save.savePath);
      void refreshEnv(false);
      if (!silent) pushToast('ok', `已加载存档「${res.save.levelName}」`);
    }
    return true;
  } catch (e) {
    if (!silent) pushToast('err', e instanceof Error ? e.message : '加载路径失败');
    return false;
  } finally {
    busy.value = false;
  }
}

// 从“最近打开”历史记录中移除一项
async function handleRemoveRecent(targetPath: string) {
  try {
    const updated = await api.removeRecent(targetPath);
    env.value = updated;
    if (localStorage.getItem('mc_last_save_path')?.toLowerCase() === targetPath.toLowerCase()) {
      if (updated.lastSavePath) {
        localStorage.setItem('mc_last_save_path', updated.lastSavePath);
      } else {
        localStorage.removeItem('mc_last_save_path');
      }
    }
  } catch (e) {
    pushToast('err', e instanceof Error ? e.message : '移除记录失败');
  }
}

// 一键解压压缩包并加载其中的存档
async function handleExtract() {
  if (!inspectResult.value?.archivePath) return;
  busy.value = true;
  try {
    const loaded = await api.extractArchive(
      inspectResult.value.archivePath,
      extractTargetDir.value,
      extractFolderName.value
    );
    inspectResult.value = {
      isArchive: false,
      archivePath: null,
      suggestedName: null,
      suggestedTargetDir: null,
      save: loaded,
    };
    pathInput.value = loaded.savePath;
    deployFolderName.value = loaded.folderName;
    localStorage.setItem('mc_last_save_path', loaded.savePath);
    pushToast('ok', `解压完成并加载存档「${loaded.levelName}」`);
    void refreshEnv(false);
  } catch (e) {
    pushToast('err', e instanceof Error ? e.message : '解压失败');
  } finally {
    busy.value = false;
  }
}

// 将 level.dat 的单人房主数据切换为指定玩家
async function handleSwitchHost(targetUuid: string, label: string) {
  if (!save.value) return;
  busy.value = true;
  try {
    const updated = await api.switchHost(save.value.savePath, targetUuid);
    if (inspectResult.value) {
      inspectResult.value = { ...inspectResult.value, save: updated };
    }
    pushToast('ok', `已将当前房主背包切换为：${label}（原房主进度已自动备份同步）`);
  } catch (e) {
    pushToast('err', e instanceof Error ? e.message : '切换失败');
  } finally {
    busy.value = false;
  }
}

// 清除 level.dat 中的 Data.Player，进入通用无房主模式
async function handleClearHost() {
  if (!save.value) return;
  busy.value = true;
  try {
    const updated = await api.clearHost(save.value.savePath);
    if (inspectResult.value) {
      inspectResult.value = { ...inspectResult.value, save: updated };
    }
    pushToast('ok', '已清除 level.dat 房主绑定！任何人打开都会按自己账号读取背包');
  } catch (e) {
    pushToast('err', e instanceof Error ? e.message : '清除绑定失败');
  } finally {
    busy.value = false;
  }
}

// 从 .mc-switcher-backups 还原指定历史备份
async function handleRestoreBackup(backupId: string) {
  if (!save.value) return;
  busy.value = true;
  try {
    const updated = await api.restoreBackup(save.value.savePath, backupId);
    if (inspectResult.value) {
      inspectResult.value = { ...inspectResult.value, save: updated };
    }
    showBackupsModal.value = false;
    pushToast('ok', `已还原至备份 ${backupId}`);
  } catch (e) {
    pushToast('err', e instanceof Error ? e.message : '还原失败');
  } finally {
    busy.value = false;
  }
}

// 打包导出可分享的 .zip 压缩包
async function handleExportZip() {
  if (!save.value) return;
  busy.value = true;
  try {
    const res = await api.exportZip(
      save.value.savePath,
      exportOutputDir.value,
      exportMode.value,
      exportMode.value === 'player' ? exportTargetUuid.value : undefined
    );
    exportResult.value = res;
    pushToast('ok', `分享压缩包已生成（${formatBytes(res.sizeBytes)}）`);
  } catch (e) {
    pushToast('err', e instanceof Error ? e.message : '导出失败');
  } finally {
    busy.value = false;
  }
}

// 将当前修复后的存档复制到指定游戏版本的 saves 目录
async function handleDeploy() {
  if (!save.value || !deployTargetSavesDir.value) return;
  busy.value = true;
  try {
    const res = await api.deploySave(
      save.value.savePath,
      deployTargetSavesDir.value,
      deployFolderName.value || save.value.folderName,
      deployOverwrite.value
    );
    showDeployModal.value = false;
    pushToast('ok', `已成功部署到：${res.deployedPath}`);
    void refreshEnv(false);
  } catch (e) {
    pushToast('err', e instanceof Error ? e.message : '部署失败');
  } finally {
    busy.value = false;
  }
}

// 打开内置磁盘浏览器
async function openFsBrowser(initialPath?: string) {
  showBrowser.value = true;
  try {
    const data = await api.listFs(initialPath || '');
    fsCurrentPath.value = data.currentPath;
    fsParentPath.value = data.parentPath;
    fsEntries.value = data.entries;
  } catch {
    const data = await api.listFs('');
    fsCurrentPath.value = data.currentPath;
    fsParentPath.value = data.parentPath;
    fsEntries.value = data.entries;
  }
}

async function navigateFs(nextPath: string) {
  try {
    const data = await api.listFs(nextPath);
    fsCurrentPath.value = data.currentPath;
    fsParentPath.value = data.parentPath;
    fsEntries.value = data.entries;
  } catch (e) {
    pushToast('err', e instanceof Error ? e.message : '读取目录失败');
  }
}

function selectFsEntry(entryPath: string) {
  showBrowser.value = false;
  void loadPath(entryPath);
}

function toggleInvPreview(uuid: string) {
  expandedInv.value[uuid] = !expandedInv.value[uuid];
}

async function copyUuid(uuid: string) {
  try {
    await navigator.clipboard.writeText(uuid);
    pushToast('ok', `已复制 UUID：${uuid}`);
  } catch {
    pushToast('err', '复制失败');
  }
}

async function handleShutdown() {
  try {
    await api.shutdown();
    pushToast('ok', '后台服务已关闭，可直接关闭此网页标签页');
  } catch {
    pushToast('err', '关闭服务请求失败');
  }
}

function openExportModal() {
  exportResult.value = null;
  showExportModal.value = true;
}

// ======================== 生命周期与初始化 ========================

onMounted(async () => {
  scanning.value = true;
  try {
    const data = await api.scanEnv();
    env.value = data;
    if (data.instances.length > 0 && !deployTargetSavesDir.value) {
      deployTargetSavesDir.value = data.instances[0].savesPath;
    }

    // 优先恢复上一次打开的存档（后端持久化状态 -> 浏览器缓存 -> 最近本地存档）
    const fallbackSave = data.discoveredSaves.find((s) => !s.isArchive) || data.discoveredSaves[0];
    const preferredPath =
      data.lastSavePath || localStorage.getItem('mc_last_save_path') || fallbackSave?.path;

    if (preferredPath) {
      const ok = await loadPath(preferredPath, true);
      if (!ok && fallbackSave && fallbackSave.path !== preferredPath) {
        await loadPath(fallbackSave.path, true);
      }
    }
  } catch (e) {
    pushToast('err', e instanceof Error ? e.message : '初始化环境扫描失败');
  } finally {
    scanning.value = false;
  }
});
</script>

<template>
  <div class="app-shell">
    <!-- ==================== 顶部导航栏 ==================== -->
    <header class="top-header">
      <div class="brand">
        <div class="brand-icon">
          <Backpack :size="22" color="#041e15" :stroke-width="2.4" />
        </div>
        <div>
          <h1>MC 存档背包同步器</h1>
          <p>Java 本地服务端引擎 · 无损二进制 NBT 读写 · 单人/联机互传不串背包</p>
        </div>
      </div>

      <div class="header-actions">
        <span
          v-if="activeLocalAccount"
          class="pill-badge pill-emerald"
          :title="`来源: ${activeLocalAccount.source}`"
        >
          <UserCheck :size="14" />
          本机账号: {{ activeLocalAccount.playerName }}
        </span>
        <span v-else class="pill-badge">
          <Users :size="14" />
          未检测到本机登录记录
        </span>

        <button class="btn btn-sm" :disabled="scanning" @click="refreshEnv(true)">
          <Loader2 v-if="scanning" :size="14" class="spin" />
          <Search v-else :size="14" />
          扫描本地存档
        </button>

        <button class="btn btn-sm" @click="openFsBrowser(save?.savePath || '')">
          <FolderOpen :size="14" />
          浏览磁盘选择
        </button>

        <button
          class="btn btn-sm btn-danger"
          title="关闭本地 Java 后台"
          @click="handleShutdown"
        >
          <Power :size="14" />
          退出程序
        </button>
      </div>
    </header>

    <!-- ==================== 路径输入与加载栏 ==================== -->
    <section class="path-bar">
      <input
        v-model="pathInput"
        class="input-field mono"
        placeholder="粘贴存档文件夹路径（含 level.dat）或 .rar / .zip / .7z 压缩包路径..."
        @keydown.enter="loadPath(pathInput)"
      />
      <button class="btn btn-sky" :disabled="busy" @click="loadPath(pathInput)">
        <Loader2 v-if="busy" :size="16" />
        <RefreshCw v-else :size="16" />
        加载存档
      </button>
    </section>

    <!-- ==================== 最近打开 & 快捷切换存档 ==================== -->
    <div v-if="env && env.recentSaves.length > 0" class="quick-chips">
      <span style="font-size: 12px; color: var(--text-dim)">最近打开：</span>
      <div
        v-for="item in env.recentSaves"
        :key="item.path"
        class="chip-btn"
        :style="
          save && item.path.toLowerCase() === save.savePath.toLowerCase()
            ? {
                borderColor: 'var(--emerald-border)',
                background: 'var(--emerald-bg)',
                color: 'var(--emerald)',
              }
            : undefined
        "
        :title="item.path"
        style="cursor: pointer"
        @click="loadPath(item.path)"
      >
        <History :size="13" />
        <span>{{ item.levelName }}</span>
        <span style="opacity: 0.65; font-size: 11px">({{ item.mcVersion }})</span>
        <button
          title="从最近列表移除"
          style="
            background: transparent;
            border: none;
            padding: 0 2px;
            color: inherit;
            opacity: 0.6;
            display: inline-flex;
            align-items: center;
          "
          @click.stop="handleRemoveRecent(item.path)"
        >
          <X :size="12" />
        </button>
      </div>
    </div>

    <div v-if="extraDiscoveredSaves.length > 0" class="quick-chips">
      <span style="font-size: 12px; color: var(--text-dim)">本地发现：</span>
      <button
        v-for="item in extraDiscoveredSaves"
        :key="item.path"
        class="chip-btn"
        @click="loadPath(item.path)"
      >
        <Archive v-if="item.isArchive" :size="13" color="#fbbf24" />
        <Gamepad2 v-else :size="13" color="#34d399" />
        <span>{{ item.levelName }}</span>
        <span style="opacity: 0.65; font-size: 11px">({{ item.sourceLabel }})</span>
      </button>
    </div>

    <!-- ==================== 压缩包解压面板 ==================== -->
    <section v-if="inspectResult?.isArchive && inspectResult.archivePath" class="panel-card">
      <div style="display: flex; align-items: center; gap: 10px; margin-bottom: 12px">
        <Archive :size="22" color="#fbbf24" />
        <div>
          <h2 style="margin: 0; font-size: 17px">检测到存档压缩包，需先解压才能读取玩家背包</h2>
          <div class="mono" style="font-size: 12.5px; color: var(--text-muted); margin-top: 3px">
            {{ inspectResult.archivePath }}
          </div>
        </div>
      </div>

      <div style="display: grid; grid-template-columns: repeat(auto-fit, minmax(260px, 1fr)); gap: 12px">
        <div>
          <div class="meta-label">解压后的存档文件夹名称</div>
          <input v-model="extractFolderName" class="input-field" style="width: 100%" />
        </div>

        <div>
          <div class="meta-label">解压到目标目录（可直接选游戏 saves 目录）</div>
          <input v-model="extractTargetDir" class="input-field mono" style="width: 100%" />
        </div>
      </div>

      <div v-if="env && env.instances.length > 0" class="quick-chips" style="margin-top: 12px">
        <span style="font-size: 12px; color: var(--text-dim)">快捷目录：</span>
        <button
          v-if="inspectResult.suggestedTargetDir"
          class="chip-btn"
          @click="extractTargetDir = inspectResult.suggestedTargetDir || ''"
        >
          压缩包同级目录
        </button>
        <button
          v-for="inst in env.instances"
          :key="inst.savesPath"
          class="chip-btn"
          @click="extractTargetDir = inst.savesPath"
        >
          {{ inst.name }} / saves
        </button>
      </div>

      <div class="action-toolbar">
        <button class="btn btn-primary" :disabled="busy" @click="handleExtract">
          <PackageCheck :size="16" />
          一键解压并加载存档
        </button>
      </div>
    </section>

    <!-- ==================== 已加载存档主工作区 ==================== -->
    <template v-if="save">
      <!-- 存档概览与 level.dat 房主绑定状态卡片 -->
      <section class="panel-card">
        <div class="hero-grid">
          <div>
            <div style="display: flex; flex-wrap: wrap; align-items: center; gap: 10px">
              <h2 style="margin: 0; font-size: 22px">{{ save.levelName }}</h2>
              <span class="pill-badge pill-sky">{{ save.mcVersion }}</span>
              <span class="pill-badge">
                {{ GAME_MODES[save.worldGameMode] ?? `模式 ${save.worldGameMode}` }}
              </span>
              <span v-if="save.allowCommands" class="pill-badge pill-violet">允许作弊</span>
            </div>

            <div
              class="mono"
              style="
                margin-top: 8px;
                font-size: 12.5px;
                color: var(--text-muted);
                display: flex;
                flex-wrap: wrap;
                align-items: center;
                gap: 8px;
              "
            >
              <span>{{ save.savePath }}</span>
              <button
                class="btn btn-sm"
                title="在 Windows 资源管理器中打开"
                @click="api.revealPath(save.savePath)"
              >
                <FolderOpen :size="13" />
                打开目录
              </button>
            </div>

            <div class="meta-grid">
              <div class="meta-box">
                <div class="meta-label">游戏天数</div>
                <div class="meta-val">第 {{ save.worldDay }} 天</div>
              </div>
              <div class="meta-box">
                <div class="meta-label">玩家人数</div>
                <div class="meta-val">{{ save.players.length }} 位玩家</div>
              </div>
              <div class="meta-box">
                <div class="meta-label">最后保存</div>
                <div class="meta-val" style="font-size: 12.5px">{{ save.lastPlayed }}</div>
              </div>
            </div>
          </div>

          <!-- 当前 level.dat 单人房主绑定状态横幅 -->
          <div :class="['host-banner', hostStatusType]">
            <div style="display: flex; align-items: center; justify-content: space-between; gap: 8px">
              <span style="font-size: 12.5px; font-weight: 700; text-transform: uppercase; letter-spacing: 0.4px">
                level.dat 单人房主绑定状态
              </span>
              <template v-if="save.hasHostPlayer">
                <span v-if="save.hostPlayer?.isLocalUser" class="pill-badge pill-emerald">
                  已同步为本机账号
                </span>
                <span v-else class="pill-badge pill-amber">当前绑定他人背包</span>
              </template>
              <span v-else class="pill-badge pill-sky">通用无房主模式</span>
            </div>

            <div
              v-if="save.hasHostPlayer && save.hostPlayer"
              style="margin-top: 12px; display: flex; align-items: center; gap: 12px"
            >
              <BlockyAvatar
                :uuid="save.hostPlayer.uuid"
                :player-name="save.hostPlayer.playerName"
                :is-host="true"
                :style-mode="avatarStyle"
                :size="56"
              />
              <div style="min-width: 0">
                <div style="font-size: 17px; font-weight: 700">{{ save.hostPlayer.playerName }}</div>
                <div style="font-size: 12.5px; color: var(--text-muted); margin-top: 2px">
                  背包 {{ save.hostPlayer.inventoryCount }} 格 · Lv.{{ save.hostPlayer.xpLevel }} ·
                  {{ GAME_MODES[save.hostPlayer.gameMode] ?? '未知模式' }}
                </div>
                <div class="mono" style="font-size: 11.5px; color: var(--text-dim); margin-top: 2px">
                  {{ save.hostPlayer.uuid }}
                </div>
              </div>
            </div>

            <div v-else style="margin-top: 12px; font-size: 13.5px; color: var(--text-muted); line-height: 1.6">
              已清除 <code class="mono">Data.Player</code>！任何人用单人打开此存档时，Minecraft
              都会自动根据其登录 UUID 从 <code class="mono">playerdata/</code> 读取自己的背包。
            </div>

            <div
              v-if="save.hasHostPlayer && !save.hostPlayer?.isLocalUser"
              style="
                margin-top: 10px;
                padding: 8px 10px;
                border-radius: 8px;
                background: rgba(245, 158, 11, 0.12);
                font-size: 12.5px;
                color: #fde68a;
                display: flex;
                align-items: center;
                gap: 7px;
              "
            >
              <ShieldAlert :size="15" style="flex-shrink: 0" />
              <span>
                现在直接用单人进游戏会继承 <b>{{ save.hostPlayer?.playerName }}</b> 的背包！
              </span>
            </div>
          </div>
        </div>

        <!-- 快捷操作工具栏 -->
        <div class="action-toolbar">
          <button
            v-if="localPlayerInSave && (!save.hasHostPlayer || !save.hostPlayer?.isLocalUser)"
            class="btn btn-primary"
            :disabled="busy"
            @click="handleSwitchHost(localPlayerInSave.uuid, localPlayerInSave.playerName)"
          >
            <Sparkles :size="16" />
            一键切回我的背包 ({{ localPlayerInSave.playerName }})
          </button>

          <button
            v-if="save.hasHostPlayer"
            class="btn btn-amber"
            :disabled="busy"
            @click="handleClearHost"
          >
            <Users :size="16" />
            清除房主绑定（通用发档模式）
          </button>

          <button class="btn btn-sky" :disabled="busy" @click="openExportModal">
            <Download :size="16" />
            打包导出分享 .zip
          </button>

          <button class="btn" :disabled="busy" @click="showDeployModal = true">
            <Send :size="16" />
            部署到游戏 saves 目录
          </button>

          <button class="btn" :disabled="busy" @click="showBackupsModal = true">
            <History :size="16" />
            备份记录 ({{ save.backups.length }})
          </button>
        </div>
      </section>

      <!-- 存档内所有玩家数据卡片列表 -->
      <section style="margin-top: 20px">
        <div
          style="
            display: flex;
            flex-wrap: wrap;
            align-items: center;
            justify-content: space-between;
            gap: 10px;
            margin-bottom: 12px;
          "
        >
          <div>
            <h3 style="margin: 0; font-size: 16px">
              存档内玩家数据列表（<span class="mono">playerdata/*.dat</span>）
            </h3>
            <span style="font-size: 12.5px; color: var(--text-muted)">
              切换房主前会自动把原房主最新数据同步回其个人文件，不会丢失任何物品
            </span>
          </div>

          <div
            style="
              display: inline-flex;
              align-items: center;
              gap: 4px;
              padding: 4px;
              border-radius: 10px;
              background: var(--bg-panel);
              border: 1px solid var(--border);
            "
          >
            <span style="font-size: 12px; color: var(--text-dim); padding: 0 6px">头像视角</span>
            <button
              :class="['btn', 'btn-sm', avatarStyle === '3d' ? 'btn-sky' : '']"
              style="padding: 5px 10px; font-size: 12px"
              @click="avatarStyle = '3d'"
            >
              3D 立体
            </button>
            <button
              :class="['btn', 'btn-sm', avatarStyle === '2d' ? 'btn-sky' : '']"
              style="padding: 5px 10px; font-size: 12px"
              @click="avatarStyle = '2d'"
            >
              2D 正脸
            </button>
          </div>
        </div>

        <div class="players-grid">
          <div
            v-for="p in save.players"
            :key="p.uuid"
            :class="['player-card', { 'active-host': p.isCurrentHost }]"
          >
            <div class="player-head">
              <div class="player-identity">
                <BlockyAvatar
                  :uuid="p.uuid"
                  :player-name="p.playerName"
                  :is-host="p.isCurrentHost"
                  :style-mode="avatarStyle"
                  :size="52"
                />
                <div style="min-width: 0">
                  <div style="display: flex; flex-wrap: wrap; align-items: center; gap: 6px">
                    <strong style="font-size: 15.5px">{{ p.playerName }}</strong>
                    <span
                      v-if="p.isLocalUser"
                      class="pill-badge pill-emerald"
                      style="padding: 2px 7px; font-size: 11px"
                    >
                      本机账号
                    </span>
                    <span
                      v-if="p.isCurrentHost"
                      class="pill-badge pill-amber"
                      style="padding: 2px 7px; font-size: 11px"
                    >
                      当前房主
                    </span>
                    <span
                      v-if="p.matchesHostData && !p.isCurrentHost"
                      class="pill-badge pill-sky"
                      style="padding: 2px 7px; font-size: 11px"
                    >
                      数据一致
                    </span>
                  </div>
                  <div style="display: flex; align-items: center; gap: 6px; margin-top: 4px">
                    <span class="mono" style="font-size: 11.5px; color: var(--text-dim)">
                      {{ p.uuid }}
                    </span>
                    <button
                      class="chip-btn"
                      style="padding: 2px 6px; font-size: 11px"
                      title="复制 UUID"
                      @click="copyUuid(p.uuid)"
                    >
                      <Copy :size="11" />
                    </button>
                  </div>
                </div>
              </div>
            </div>

            <div class="player-stats">
              <div class="stat-cell">
                <div class="k">背包 / 末影箱</div>
                <div class="v">{{ p.inventoryCount }} 格 / {{ p.enderChestCount }} 格</div>
              </div>
              <div class="stat-cell">
                <div class="k">经验 / 模式</div>
                <div class="v">
                  Lv.{{ p.xpLevel }} · {{ GAME_MODES[p.gameMode] ?? p.gameMode }}
                </div>
              </div>
              <div class="stat-cell">
                <div class="k">生命 / 饰品栏</div>
                <div class="v" style="display: flex; align-items: center; gap: 4px">
                  <Heart :size="12" color="#fb7185" />
                  <span>{{ p.health }}</span>
                  <span v-if="p.hasCurios" style="color: var(--emerald); font-size: 11.5px">
                    · Curios
                  </span>
                </div>
              </div>
            </div>

            <div style="font-size: 12px; color: var(--text-muted); display: flex; flex-wrap: wrap; gap: 10px">
              <span style="display: inline-flex; align-items: center; gap: 4px">
                <Compass :size="13" />
                {{ shortItemName(p.dimension) }} [{{ p.pos.join(', ') }}]
              </span>
              <span style="color: var(--text-dim)">更新: {{ p.lastModified }}</span>
            </div>

            <div v-if="p.inventoryPreview.length > 0">
              <button
                class="chip-btn"
                style="width: 100%; justify-content: space-between"
                @click="toggleInvPreview(p.uuid)"
              >
                <span>查看随身物品预览（前 {{ p.inventoryPreview.length }} 格）</span>
                <ChevronUp v-if="expandedInv[p.uuid]" :size="14" />
                <ChevronDown v-else :size="14" />
              </button>
              <div v-if="expandedInv[p.uuid]" class="inv-pills" style="margin-top: 8px">
                <span
                  v-for="(item, idx) in p.inventoryPreview"
                  :key="`${item.slot}-${idx}`"
                  class="inv-pill mono"
                >
                  {{ shortItemName(item.id) }} ×{{ item.count }}
                </span>
              </div>
            </div>

            <div style="margin-top: auto; padding-top: 4px">
              <button
                v-if="p.isCurrentHost && p.matchesHostData"
                class="btn btn-sm"
                style="width: 100%"
                disabled
              >
                <CheckCircle2 :size="14" color="#34d399" />
                当前单人房主已绑定此玩家
              </button>
              <button
                v-else
                :class="['btn', 'btn-sm', p.isLocalUser ? 'btn-primary' : 'btn-sky']"
                style="width: 100%"
                :disabled="busy"
                @click="handleSwitchHost(p.uuid, p.playerName)"
              >
                <UserCheck :size="14" />
                设为当前房主（单人加载此背包）
              </button>
            </div>
          </div>
        </div>
      </section>
    </template>

    <!-- ==================== 尚未加载存档的空状态 ==================== -->
    <section
      v-if="!inspectResult && !busy"
      class="panel-card"
      style="text-align: center; padding: 48px 24px"
    >
      <Gamepad2 :size="40" color="#38bdf8" style="margin-bottom: 12px" />
      <h2 style="margin: 0; font-size: 18px">尚未加载存档</h2>
      <p style="color: var(--text-muted); max-width: 520px; margin: 8px auto 18px; line-height: 1.6">
        点击上方“扫描本地存档”或“浏览磁盘选择”，选中你的 Minecraft 存档文件夹或朋友发来的
        .rar / .zip 压缩包即可一键识别并切换背包。
      </p>
      <div style="display: flex; justify-content: center; gap: 10px">
        <button class="btn btn-primary" @click="refreshEnv(true)">
          <Search :size="15" />
          扫描本地存档
        </button>
        <button class="btn" @click="openFsBrowser('')">
          <FolderOpen :size="15" />
          浏览本地磁盘
        </button>
      </div>
    </section>

    <!-- ==================== 弹窗 1：磁盘与文件夹浏览器 ==================== -->
    <div v-if="showBrowser" class="modal-backdrop" @click="showBrowser = false">
      <div class="modal-box" @click.stop>
        <div class="modal-header">
          <div style="display: flex; align-items: center; gap: 8px">
            <HardDrive :size="18" color="#38bdf8" />
            <strong>选择存档文件夹或压缩包</strong>
          </div>
          <button class="btn btn-sm" @click="showBrowser = false">
            <X :size="15" />
          </button>
        </div>
        <div class="modal-body">
          <div style="display: flex; gap: 8px; align-items: center">
            <button
              class="btn btn-sm"
              :disabled="!fsCurrentPath"
              @click="navigateFs(fsParentPath)"
            >
              <ArrowUp :size="14" />
              上一级
            </button>
            <div class="mono" style="font-size: 12.5px; color: var(--text-muted); word-break: break-all">
              {{ fsCurrentPath || '此电脑 / 磁盘根目录' }}
            </div>
          </div>

          <div v-for="entry in fsEntries" :key="entry.path" class="list-row">
            <div
              :style="{
                display: 'flex',
                alignItems: 'center',
                gap: '10px',
                minWidth: 0,
                flex: 1,
                cursor: entry.directory ? 'pointer' : 'default',
              }"
              @click="entry.directory && navigateFs(entry.path)"
            >
              <Gamepad2 v-if="entry.saveFolder" :size="18" color="#34d399" />
              <Archive v-else-if="entry.archiveFile" :size="18" color="#fbbf24" />
              <Folder v-else :size="18" color="#93a4bf" />
              <div style="min-width: 0">
                <div style="font-weight: 600; font-size: 14px; word-break: break-all">
                  {{ entry.name }}
                </div>
                <div style="font-size: 11.5px; color: var(--text-dim)">
                  {{
                    entry.saveFolder
                      ? 'Minecraft 存档目录'
                      : entry.archiveFile
                        ? `压缩包 · ${formatBytes(entry.size)}`
                        : entry.directory
                          ? '文件夹'
                          : formatBytes(entry.size)
                  }}
                </div>
              </div>
            </div>

            <div style="display: flex; gap: 6px">
              <button
                v-if="entry.saveFolder || entry.archiveFile"
                class="btn btn-sm btn-primary"
                @click="selectFsEntry(entry.path)"
              >
                选中加载
              </button>
              <button v-if="entry.directory" class="btn btn-sm" @click="navigateFs(entry.path)">
                进入
              </button>
            </div>
          </div>
        </div>
      </div>
    </div>

    <!-- ==================== 弹窗 2：本地环境扫描结果 ==================== -->
    <div v-if="showScanModal && env" class="modal-backdrop" @click="showScanModal = false">
      <div class="modal-box" @click.stop>
        <div class="modal-header">
          <div style="display: flex; align-items: center; gap: 8px">
            <Search :size="18" color="#34d399" />
            <strong>本地环境扫描结果</strong>
          </div>
          <button class="btn btn-sm" @click="showScanModal = false">
            <X :size="15" />
          </button>
        </div>
        <div class="modal-body">
          <div style="font-size: 12.5px; color: var(--text-muted)">
            已扫描路径：{{ env.roots.join(' ; ') || '未找到 .minecraft 根目录' }}
          </div>

          <div
            v-if="env.discoveredSaves.length === 0"
            style="padding: 20px; text-align: center; color: var(--text-dim)"
          >
            暂未发现存档，请使用“浏览磁盘选择”手动定位。
          </div>

          <div v-for="s in env.discoveredSaves" :key="s.path" class="list-row">
            <div style="min-width: 0">
              <div style="display: flex; align-items: center; gap: 8px">
                <Archive v-if="s.isArchive" :size="16" color="#fbbf24" />
                <Gamepad2 v-else :size="16" color="#34d399" />
                <strong>{{ s.levelName }}</strong>
                <span class="pill-badge" style="padding: 2px 7px; font-size: 11px">
                  {{ s.sourceLabel }}
                </span>
              </div>
              <div
                class="mono"
                style="font-size: 11.5px; color: var(--text-dim); margin-top: 4px; word-break: break-all"
              >
                {{ s.path }}
              </div>
            </div>
            <button
              class="btn btn-sm btn-primary"
              @click="
                showScanModal = false;
                loadPath(s.path);
              "
            >
              加载
            </button>
          </div>
        </div>
      </div>
    </div>

    <!-- ==================== 弹窗 3：打包导出分享 .zip ==================== -->
    <div v-if="showExportModal && save" class="modal-backdrop" @click="showExportModal = false">
      <div class="modal-box" @click.stop>
        <div class="modal-header">
          <div style="display: flex; align-items: center; gap: 8px">
            <Download :size="18" color="#38bdf8" />
            <strong>打包导出可分享 .zip 存档</strong>
          </div>
          <button class="btn btn-sm" @click="showExportModal = false">
            <X :size="15" />
          </button>
        </div>
        <div class="modal-body">
          <div style="font-size: 13.5px; color: var(--text-muted); line-height: 1.6">
            打包过程仅在生成的 <code class="mono">.zip</code> 中调整房主字段，不会改动你本地磁盘上的当前存档。
          </div>

          <div class="list-row" style="cursor: pointer" @click="exportMode = 'universal'">
            <div>
              <strong>通用无房主模式（推荐发给朋友）</strong>
              <div style="font-size: 12.5px; color: var(--text-muted); margin-top: 2px">
                自动移除压缩包内 level.dat 的 Data.Player（并确保当前房主背包完整保存在 playerdata），任何朋友收到后直接解压打开都会读取自己的背包！
              </div>
            </div>
            <input v-model="exportMode" type="radio" value="universal" />
          </div>

          <div class="list-row" style="cursor: pointer" @click="exportMode = 'player'">
            <div style="flex: 1">
              <strong>指定某位朋友为房主</strong>
              <div style="font-size: 12.5px; color: var(--text-muted); margin-top: 2px">
                直接把选中玩家的背包写入压缩包内 level.dat，适合明确知道下一个由谁开服时使用。
              </div>
              <select
                v-if="exportMode === 'player'"
                v-model="exportTargetUuid"
                class="input-field"
                style="margin-top: 8px; width: 100%"
                @click.stop
              >
                <option v-for="p in save.players" :key="p.uuid" :value="p.uuid">
                  {{ p.playerName }} ({{ p.inventoryCount }} 格物品)
                </option>
              </select>
            </div>
            <input v-model="exportMode" type="radio" value="player" />
          </div>

          <div>
            <div class="meta-label">输出目录（留空则默认保存在当前存档同级目录）</div>
            <input
              v-model="exportOutputDir"
              class="input-field mono"
              style="width: 100%"
              placeholder="默认：存档所在父目录"
            />
          </div>

          <div v-if="exportResult" class="host-banner is-local">
            <div style="font-weight: 700; color: var(--emerald)">导出成功！</div>
            <div class="mono" style="font-size: 12px; margin-top: 4px; word-break: break-all">
              {{ exportResult.zipPath }} ({{ formatBytes(exportResult.sizeBytes) }})
            </div>
            <button
              class="btn btn-sm btn-primary"
              style="margin-top: 10px"
              @click="api.revealPath(exportResult.zipPath)"
            >
              <FolderOpen :size="14" />
              在资源管理器中定位压缩包
            </button>
          </div>

          <div style="display: flex; justify-content: flex-end; gap: 10px">
            <button class="btn" @click="showExportModal = false">关闭</button>
            <button class="btn btn-sky" :disabled="busy" @click="handleExportZip">
              <Download :size="15" />
              立即打包 .zip
            </button>
          </div>
        </div>
      </div>
    </div>

    <!-- ==================== 弹窗 4：部署到游戏 saves 目录 ==================== -->
    <div v-if="showDeployModal && save" class="modal-backdrop" @click="showDeployModal = false">
      <div class="modal-box" @click.stop>
        <div class="modal-header">
          <div style="display: flex; align-items: center; gap: 8px">
            <Send :size="18" color="#34d399" />
            <strong>部署到游戏版本 saves 目录</strong>
          </div>
          <button class="btn btn-sm" @click="showDeployModal = false">
            <X :size="15" />
          </button>
        </div>
        <div class="modal-body">
          <div>
            <div class="meta-label">选择目标游戏版本（saves 目录）</div>
            <select
              v-if="env && env.instances.length > 0"
              v-model="deployTargetSavesDir"
              class="input-field"
              style="width: 100%"
            >
              <option v-for="inst in env.instances" :key="inst.savesPath" :value="inst.savesPath">
                {{ inst.name }} ({{ inst.savesPath }})
              </option>
            </select>
            <input
              v-else
              v-model="deployTargetSavesDir"
              class="input-field mono"
              style="width: 100%"
              placeholder="输入目标 saves 文件夹路径"
            />
          </div>

          <div>
            <div class="meta-label">目标存档文件夹名称</div>
            <input v-model="deployFolderName" class="input-field" style="width: 100%" />
          </div>

          <label style="display: flex; align-items: center; gap: 8px; font-size: 13.5px; cursor: pointer">
            <input v-model="deployOverwrite" type="checkbox" />
            <span>如果目标 saves 内已存在同名存档，自动备份旧 level.dat 后覆盖更新</span>
          </label>

          <div style="display: flex; justify-content: flex-end; gap: 10px">
            <button class="btn" @click="showDeployModal = false">取消</button>
            <button
              class="btn btn-primary"
              :disabled="busy || !deployTargetSavesDir"
              @click="handleDeploy"
            >
              <Send :size="15" />
              开始部署
            </button>
          </div>
        </div>
      </div>
    </div>

    <!-- ==================== 弹窗 5：自动备份记录与还原 ==================== -->
    <div v-if="showBackupsModal && save" class="modal-backdrop" @click="showBackupsModal = false">
      <div class="modal-box" @click.stop>
        <div class="modal-header">
          <div style="display: flex; align-items: center; gap: 8px">
            <History :size="18" color="#a78bfa" />
            <strong>自动备份记录与一键还原</strong>
          </div>
          <button class="btn btn-sm" @click="showBackupsModal = false">
            <X :size="15" />
          </button>
        </div>
        <div class="modal-body">
          <div
            v-if="save.backups.length === 0"
            style="padding: 24px; text-align: center; color: var(--text-dim)"
          >
            暂无备份记录。每次执行切换房主或清除绑定时都会自动创建安全备份。
          </div>

          <div v-for="b in save.backups" :key="b.id" class="list-row">
            <div>
              <div style="font-weight: 600">{{ b.action }}</div>
              <div style="font-size: 12px; color: var(--text-muted); margin-top: 3px">
                时间：{{ b.createdAt }}
                <template v-if="b.previousHostName">
                  · 操作前房主：{{ b.previousHostName }}
                </template>
              </div>
            </div>
            <button
              class="btn btn-sm btn-amber"
              :disabled="busy"
              @click="handleRestoreBackup(b.id)"
            >
              <RotateCcw :size="13" />
              还原此备份
            </button>
          </div>
        </div>
      </div>
    </div>

    <!-- ==================== 全局 Toast 提示 ==================== -->
    <div class="toast-stack">
      <div v-for="t in toasts" :key="t.id" :class="['toast', t.kind]">
        <CheckCircle2 v-if="t.kind === 'ok'" :size="17" />
        <ShieldAlert v-else :size="17" />
        <span>{{ t.text }}</span>
      </div>
    </div>
  </div>
</template>
