import { Plugin } from "@opencode/plugin"
import { RecoveryNavRpc } from "./rpc.js"

type Ack = {
  sessionID: string
  directory: string
  activeSessionID: string
  at: number
}
type Latest = { sessionID: string; at: number }
type Shared = { acks: Map<string, Ack>; last: Map<string, Latest> }

const registry = globalThis as typeof globalThis & Record<symbol, unknown>
const runtimeKey = Symbol.for("opencode-recovery-nav.v3.runtime")
const shared = (registry[runtimeKey] ??= {
  acks: new Map<string, Ack>(),
  last: new Map<string, Latest>(),
}) as Shared

function keyOf(directory: string, sessionID: string) {
  return `${directory}\u0000${sessionID}`
}

export default Plugin.define({
  id: "opencode-recovery-nav",
  async setup(ctx) {
    const registration = await ctx.rpc.register(RecoveryNavRpc, {
      async navigate({ sessionID, directory }) {
        const target = directory || ctx.location.directory
        const at = Date.now()
        shared.last.set(target, { sessionID, at })
        await registration.events.emit("navigate", {
          sessionID,
          directory: target,
          at,
        })
        return { ok: true }
      },
      async latest({ directory }) {
        const value = shared.last.get(directory)
        return value
          ? { found: true, sessionID: value.sessionID, at: value.at }
          : { found: false, sessionID: "", at: 0 }
      },
      async ack({ sessionID, directory, activeSessionID }) {
        shared.acks.set(keyOf(directory, sessionID), {
          sessionID,
          directory,
          activeSessionID,
          at: Date.now(),
        })
        return {}
      },
      async status() {
        return { acks: [...shared.acks.values()].slice(-32) }
      },
    })
    return () => registration.dispose()
  },
})
