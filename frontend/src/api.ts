import type {
  DeployResultDto,
  EnvScanDto,
  ExportZipResultDto,
  FsEntryDto,
  InspectResultDto,
  SaveInspectDto,
} from './types';

async function request<T>(url: string, init?: RequestInit): Promise<T> {
  const res = await fetch(url, {
    headers: { 'Content-Type': 'application/json' },
    ...init,
  });
  const text = await res.text();
  let data: unknown = {};
  if (text) {
    try {
      data = JSON.parse(text);
    } catch {
      data = { error: text };
    }
  }
  if (!res.ok) {
    const errMsg =
      typeof data === 'object' && data !== null && 'error' in data
        ? String((data as { error: unknown }).error)
        : `HTTP ${res.status}`;
    throw new Error(errMsg);
  }
  return data as T;
}

export const api = {
  scanEnv: () => request<EnvScanDto>('/api/env/scan'),
  removeRecent: (path: string) =>
    request<EnvScanDto>('/api/env/recent/remove', {
      method: 'POST',
      body: JSON.stringify({ path }),
    }),
  listFs: (path?: string) =>
    request<{ currentPath: string; parentPath: string; entries: FsEntryDto[] }>(
      `/api/fs/list${path ? `?path=${encodeURIComponent(path)}` : ''}`
    ),
  inspectPath: (path: string) =>
    request<InspectResultDto>('/api/save/inspect', {
      method: 'POST',
      body: JSON.stringify({ path }),
    }),
  extractArchive: (archivePath: string, targetParentDir: string, folderName: string) =>
    request<SaveInspectDto>('/api/save/extract', {
      method: 'POST',
      body: JSON.stringify({ archivePath, targetParentDir, folderName }),
    }),
  switchHost: (savePath: string, targetUuid: string) =>
    request<SaveInspectDto>('/api/save/switch-host', {
      method: 'POST',
      body: JSON.stringify({ savePath, targetUuid }),
    }),
  clearHost: (savePath: string) =>
    request<SaveInspectDto>('/api/save/clear-host', {
      method: 'POST',
      body: JSON.stringify({ savePath }),
    }),
  restoreBackup: (savePath: string, backupId: string) =>
    request<SaveInspectDto>('/api/save/restore-backup', {
      method: 'POST',
      body: JSON.stringify({ savePath, backupId }),
    }),
  exportZip: (savePath: string, outputDir: string, mode: string, targetUuid?: string) =>
    request<ExportZipResultDto>('/api/save/export-zip', {
      method: 'POST',
      body: JSON.stringify({ savePath, outputDir, mode, targetUuid }),
    }),
  deploySave: (savePath: string, targetSavesDir: string, folderName: string, overwrite: boolean) =>
    request<DeployResultDto>('/api/save/deploy', {
      method: 'POST',
      body: JSON.stringify({ savePath, targetSavesDir, folderName, overwrite }),
    }),
  revealPath: (path: string) =>
    request<{ ok: boolean }>('/api/fs/reveal', {
      method: 'POST',
      body: JSON.stringify({ path }),
    }),
  shutdown: () =>
    request<{ ok: boolean }>('/api/app/shutdown', {
      method: 'POST',
    }),
};
