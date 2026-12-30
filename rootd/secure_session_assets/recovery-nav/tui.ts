import { Plugin } from "@opencode/plugin/tui"
import { RecoveryNavRpc } from "./rpc.js"

const RECENT_MS = 2 * 60 * 1000

function clean(path: string | undefined) {
  if (!path) return undefined
  const trimmed = path.replace(/\/+$/, "")
  return trimmed || "/"
}

export default Plugin.define({
  id: "opencode-recovery-nav",
  setup(ctx) {
    const rpc = ctx.client.rpc(RecoveryNavRpc)
    const here = clean(ctx.location?.directory)
    let applied = ""
    let applying = false
    const failed = (error: unknown) =>
      ctx.ui.toast.show({
        title: "Session recovery",
        message: error instanceof Error ? error.message : String(error),
        variant: "error",
      })
    const apply = async (sessionID: string, at: number) => {
      if (!here || applying) return
      const key = `${sessionID}:${at}`
      if (applied === key) return
      applying = true
      try {
        await ctx.data.session.sync(sessionID)
        ctx.ui.tabs.focus(sessionID)
        ctx.ui.router.navigate({ type: "session", sessionID })
        const route = ctx.ui.router.current()
        await rpc.ack(
          {
            sessionID,
            directory: here,
            activeSessionID: route.type === "session" ? route.sessionID : "",
          },
          { location: { directory: here } },
        )
        applied = key
      } catch (error) {
        failed(error)
      } finally {
        applying = false
      }
    }
    const offEvent = rpc.events.on("navigate", async ({ data }) => {
      const target = clean(data.directory)
      if (!here || !target || here !== target) return
      await apply(data.sessionID, data.at)
    })
    const syncLatest = async () => {
      if (!here) return
      try {
        const latest = await rpc.latest(
          { directory: here },
          { location: { directory: here } },
        )
        if (!latest.found || Date.now() - latest.at > RECENT_MS) return
        await apply(latest.sessionID, latest.at)
      } catch {
        // The server can be restarting; server.connected will trigger another sync.
      }
    }
    const offConnected = ctx.data.on("server.connected", () => {
      void syncLatest()
    })
    void syncLatest()
    return () => {
      offEvent()
      offConnected()
    }
  },
})
