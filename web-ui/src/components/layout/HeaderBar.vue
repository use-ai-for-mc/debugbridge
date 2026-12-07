<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { useConnectionStore } from '../../stores/connection'

interface RemoteSessionItem {
  state: string
  baseUrl: string
  endpointHost: string
  accountLabel?: string
  lastError?: string
}

const connection = useConnectionStore()
const portInput = ref('')
const showPortInput = ref(false)

const showRemotePopover = ref(false)
const remoteEndpoint = ref('')
const remoteCode = ref('')
const remotePairing = ref(false)
const remoteNotice = ref('')
const remoteSessions = ref<RemoteSessionItem[]>([])
let remoteTimer: ReturnType<typeof setInterval> | null = null

const connectedCount = computed(() =>
  remoteSessions.value.filter((s) => s.state === 'connected').length
)

async function fetchRemoteStatus() {
  try {
    const resp = await fetch('/api/remote/status')
    if (resp.ok) {
      const data = (await resp.json()) as { sessions?: RemoteSessionItem[] }
      remoteSessions.value = data.sessions || []
    }
  } catch {
    // Running standalone Vite dev server without embedded Java WebUiServer
  }
}

async function handleRemotePair() {
  if (!remoteEndpoint.value.trim() || !remoteCode.value.trim() || remotePairing.value) return
  remotePairing.value = true
  remoteNotice.value = ''
  try {
    const resp = await fetch('/api/remote/pair', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        endpoint: remoteEndpoint.value.trim(),
        code: remoteCode.value.trim()
      })
    })
    const data = (await resp.json().catch(() => ({}))) as {
      ok?: boolean
      error?: string
      accountLabel?: string
      baseUrl?: string
    }
    if (!resp.ok || !data.ok) {
      remoteNotice.value = data.error || 'Pairing failed'
    } else {
      remoteCode.value = ''
      remoteNotice.value = `Paired (${data.accountLabel || data.baseUrl || 'connected'})`
    }
    await fetchRemoteStatus()
  } catch (e) {
    remoteNotice.value = e instanceof Error ? e.message : 'Request failed'
  } finally {
    remotePairing.value = false
  }
}

async function handleRemoteDisconnect(endpoint?: string) {
  try {
    await fetch('/api/remote/disconnect', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ endpoint: endpoint || 'all' })
    })
    remoteNotice.value = endpoint ? `Disconnected ${endpoint}` : 'Disconnected all'
    await fetchRemoteStatus()
  } catch {
    // ignore
  }
}

onMounted(() => {
  void fetchRemoteStatus()
  remoteTimer = setInterval(() => void fetchRemoteStatus(), 3000)
})

onUnmounted(() => {
  if (remoteTimer) clearInterval(remoteTimer)
})

async function handleConnect() {
  if (connection.isConnected) {
    connection.disconnect()
  } else {
    const port = portInput.value ? parseInt(portInput.value) : undefined
    try {
      await connection.connect(port)
      showPortInput.value = false
      portInput.value = ''
    } catch {
      // Error is stored in connection.error
    }
  }
}

function togglePortInput() {
  showPortInput.value = !showPortInput.value
}
</script>

<template>
  <header class="h-12 bg-zinc-900 border-b border-zinc-800 flex items-center px-4 gap-4 relative">
    <!-- Logo/Title -->
    <div class="flex items-center gap-2">
      <div class="w-6 h-6 bg-green-500 rounded flex items-center justify-center text-xs font-bold text-black">
        DB
      </div>
      <span class="font-semibold text-zinc-100">DebugBridge</span>
    </div>

    <!-- Connection status -->
    <div class="flex items-center gap-2 ml-auto">
      <!-- Remote Bridge Popover Trigger -->
      <div class="relative">
        <button
          @click="showRemotePopover = !showRemotePopover"
          class="px-2.5 py-1 text-xs rounded border border-zinc-700 bg-zinc-800 hover:bg-zinc-700 flex items-center gap-1.5"
          title="Connect to external remote debuggers"
        >
          <span
            class="w-2 h-2 rounded-full"
            :class="{
              'bg-emerald-400': connectedCount > 0,
              'bg-amber-400': connectedCount === 0 && remoteSessions.length > 0,
              'bg-zinc-500': remoteSessions.length === 0
            }"
          ></span>
          <span>
            {{
              remoteSessions.length === 1
                ? `Remote: ${remoteSessions[0].endpointHost}`
                : remoteSessions.length > 1
                  ? `Remote (${remoteSessions.length})`
                  : 'Remote Debuggers'
            }}
          </span>
        </button>

        <div
          v-if="showRemotePopover"
          class="absolute right-0 top-9 w-84 bg-zinc-900 border border-zinc-700 rounded-lg shadow-xl p-3 z-50 text-xs flex flex-col gap-2.5"
        >
          <div class="font-semibold text-zinc-100 flex items-center justify-between">
            <span>External Debuggers (Ephemeral)</span>
            <button
              v-if="remoteSessions.length > 1"
              @click="handleRemoteDisconnect()"
              class="text-[11px] text-red-400 hover:underline"
            >
              Disconnect all
            </button>
          </div>
          <p class="text-zinc-400 leading-relaxed">
            Session tokens stay in RAM only and expire automatically when Minecraft closes.
          </p>

          <div v-if="remoteSessions.length > 0" class="flex flex-col gap-1.5">
            <div
              v-for="sess in remoteSessions"
              :key="sess.baseUrl"
              class="bg-zinc-800/80 border border-zinc-700 rounded px-2.5 py-2 flex items-center justify-between gap-2"
            >
              <div class="min-w-0">
                <div class="font-medium text-zinc-200 truncate">
                  {{ sess.endpointHost }}
                  <span v-if="sess.accountLabel" class="text-zinc-400">({{ sess.accountLabel }})</span>
                </div>
                <div class="text-[11px] uppercase tracking-wider text-zinc-400">{{ sess.state }}</div>
              </div>
              <button
                @click="handleRemoteDisconnect(sess.endpointHost)"
                class="btn btn-secondary text-[11px] px-2 py-1 shrink-0"
              >
                Disconnect
              </button>
            </div>
          </div>

          <div class="border-t border-zinc-800 pt-2 flex flex-col gap-1.5">
            <div class="text-[11px] font-medium text-zinc-300">Add Debugger Connection</div>
            <input
              v-model="remoteEndpoint"
              type="text"
              placeholder="Debugger host (e.g. debugger.example.com)"
              class="px-2 py-1.5 bg-zinc-800 border border-zinc-700 rounded text-zinc-100 focus:outline-none focus:border-zinc-500"
            />
            <input
              v-model="remoteCode"
              type="text"
              placeholder="Pairing code (e.g. 7K9P-2X4M)"
              class="px-2 py-1.5 bg-zinc-800 border border-zinc-700 rounded text-zinc-100 focus:outline-none focus:border-zinc-500"
              @keyup.enter="handleRemotePair"
            />
            <button
              @click="handleRemotePair"
              :disabled="remotePairing || !remoteEndpoint.trim() || !remoteCode.trim()"
              class="btn btn-primary text-xs w-full"
            >
              {{ remotePairing ? 'Pairing...' : 'Pair & Connect' }}
            </button>
          </div>
          <div v-if="remoteNotice" class="text-[11px] text-amber-300">
            {{ remoteNotice }}
          </div>
        </div>
      </div>

      <!-- Session info -->
      <div v-if="connection.sessionInfo" class="text-xs text-zinc-400">
        MC {{ connection.sessionInfo.version }}
        <span class="text-zinc-600">|</span>
        Port {{ connection.port }}
      </div>

      <!-- Port input -->
      <div v-if="showPortInput && !connection.isConnected" class="flex items-center gap-1">
        <input
          v-model="portInput"
          type="number"
          placeholder="9876"
          class="w-20 px-2 py-1 text-xs bg-zinc-800 border border-zinc-700 rounded focus:outline-none focus:border-zinc-500"
          @keyup.enter="handleConnect"
        />
      </div>

      <!-- Port toggle button -->
      <button
        v-if="!connection.isConnected"
        @click="togglePortInput"
        class="text-xs text-zinc-500 hover:text-zinc-300"
        title="Specify port"
      >
        ⚙
      </button>

      <!-- Status dot -->
      <div
        class="status-dot"
        :class="{
          'status-connected': connection.isConnected,
          'status-connecting': connection.isConnecting,
          'status-disconnected': !connection.isConnected && !connection.isConnecting
        }"
      ></div>

      <!-- Connect/Disconnect button -->
      <button
        @click="handleConnect"
        :disabled="connection.isConnecting"
        class="btn text-xs"
        :class="connection.isConnected ? 'btn-secondary' : 'btn-primary'"
      >
        {{ connection.isConnecting ? 'Connecting...' : connection.isConnected ? 'Disconnect' : 'Connect' }}
      </button>
    </div>

    <!-- Error display -->
    <div v-if="connection.error" class="text-xs text-red-400 max-w-xs truncate" :title="connection.error">
      {{ connection.error }}
    </div>
  </header>
</template>
