<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { User } from 'lucide-vue-next';

// 接收玩家 UUID、玩家名、房主高亮标记、视角模式与尺寸
const props = withDefaults(
  defineProps<{
    uuid: string;
    playerName?: string;
    isHost: boolean;
    styleMode?: '3d' | '2d';
    size?: number;
  }>(),
  {
    playerName: '',
    styleMode: '3d',
    size: 52,
  }
);

const loaded = ref(false);
const errored = ref(false);

// 请求后端实时渲染的正版/缓存/官方默认皮肤头像
const avatarUrl = computed(() => {
  const uid = encodeURIComponent(props.uuid);
  const name = encodeURIComponent(props.playerName || '');
  return `/api/avatar/${uid}?name=${name}&style=${props.styleMode}`;
});

watch(avatarUrl, () => {
  loaded.value = false;
  errored.value = false;
});
</script>

<template>
  <div
    :style="{
      width: `${size}px`,
      height: `${size}px`,
      borderRadius: '12px',
      background: isHost
        ? 'radial-gradient(circle at 30% 25%, rgba(52, 211, 153, 0.22), rgba(14, 20, 31, 0.92))'
        : 'radial-gradient(circle at 30% 25%, rgba(56, 189, 248, 0.16), rgba(14, 20, 31, 0.92))',
      border: isHost
        ? '1px solid rgba(52, 211, 153, 0.45)'
        : '1px solid rgba(55, 72, 104, 0.7)',
      boxShadow: isHost ? '0 0 14px rgba(52, 211, 153, 0.18)' : '0 4px 12px rgba(0, 0, 0, 0.28)',
      display: 'flex',
      alignItems: 'center',
      justifyContent: 'center',
      overflow: 'hidden',
      flexShrink: 0,
      padding: styleMode === '3d' ? '3px' : '4px',
    }"
  >
    <img
      v-if="!errored"
      :src="avatarUrl"
      :alt="playerName || uuid"
      :style="{
        width: '100%',
        height: '100%',
        objectFit: 'contain',
        borderRadius: styleMode === '2d' ? '6px' : '0px',
        imageRendering: styleMode === '2d' ? 'pixelated' : 'auto',
        filter:
          styleMode === '3d'
            ? 'drop-shadow(0 4px 6px rgba(0, 0, 0, 0.52))'
            : 'drop-shadow(0 2px 4px rgba(0, 0, 0, 0.4))',
        opacity: loaded ? 1 : 0.35,
        transition: 'opacity 0.2s ease',
      }"
      @load="loaded = true"
      @error="errored = true"
    />
    <User v-else :size="Math.round(size * 0.46)" color="#93a4bf" />
  </div>
</template>
