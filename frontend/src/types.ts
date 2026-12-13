export interface ItemPreviewDto {
  slot: number;
  id: string;
  count: number;
}

export interface PlayerSummaryDto {
  uuid: string;
  playerName: string;
  nameSource: string;
  isCurrentHost: boolean;
  matchesHostData: boolean;
  isLocalUser: boolean;
  inventoryCount: number;
  inventoryPreview: ItemPreviewDto[];
  enderChestCount: number;
  hasCurios: boolean;
  xpLevel: number;
  health: number;
  foodLevel: number;
  gameMode: number;
  dimension: string;
  pos: number[];
  lastModified: string;
}

export interface LocalAccountDto {
  playerName: string;
  uuid: string;
  source: string;
}

export interface BackupEntryDto {
  id: string;
  createdAt: string;
  action: string;
  previousHostUuid: string | null;
  previousHostName: string | null;
}

export interface SaveInspectDto {
  savePath: string;
  folderName: string;
  levelName: string;
  mcVersion: string;
  worldGameMode: number;
  allowCommands: boolean;
  worldDay: number;
  lastPlayed: string;
  hasHostPlayer: boolean;
  hostPlayer: PlayerSummaryDto | null;
  localAccount: LocalAccountDto | null;
  players: PlayerSummaryDto[];
  backups: BackupEntryDto[];
}

export interface McInstanceDto {
  name: string;
  instancePath: string;
  savesPath: string;
  saveCount: number;
}

export interface DiscoveredSaveDto {
  name: string;
  levelName: string;
  path: string;
  sourceLabel: string;
  isArchive: boolean;
  lastModified: string;
}

export interface RecentSaveDto {
  path: string;
  levelName: string;
  mcVersion: string;
  lastOpenedAt: string;
}

export interface FsEntryDto {
  name: string;
  path: string;
  directory: boolean;
  saveFolder: boolean;
  archiveFile: boolean;
  size: number;
  lastModified: string;
}

export interface EnvScanDto {
  localAccount: LocalAccountDto | null;
  lastSavePath: string | null;
  recentSaves: RecentSaveDto[];
  instances: McInstanceDto[];
  discoveredSaves: DiscoveredSaveDto[];
  roots: string[];
}

export interface InspectResultDto {
  isArchive: boolean;
  archivePath: string | null;
  suggestedName: string | null;
  suggestedTargetDir: string | null;
  save: SaveInspectDto | null;
}

export interface ExportZipResultDto {
  zipPath: string;
  sizeBytes: number;
}

export interface DeployResultDto {
  deployedPath: string;
}
