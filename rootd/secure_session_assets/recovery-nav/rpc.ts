import { Rpc } from "@opencode/plugin/rpc"
import { Schema } from "effect"

const Empty = Schema.Struct({}).pipe(Schema.toStandardSchemaV1)
const DirectoryOnly = Schema.Struct({ directory: Schema.String }).pipe(
  Schema.toStandardSchemaV1,
)
const Ack = Schema.Struct({
  sessionID: Schema.String,
  directory: Schema.String,
  activeSessionID: Schema.String,
  at: Schema.Number,
})

export const RecoveryNavRpc = Rpc.define({
  id: "opencode-recovery-nav",
  methods: {
    navigate: {
      input: Schema.Struct({
        sessionID: Schema.String,
        directory: Schema.optionalKey(Schema.String),
      }).pipe(Schema.toStandardSchemaV1),
      output: Schema.Struct({ ok: Schema.Boolean }).pipe(Schema.toStandardSchemaV1),
    },
    latest: {
      input: DirectoryOnly,
      output: Schema.Struct({
        found: Schema.Boolean,
        sessionID: Schema.String,
        at: Schema.Number,
      }).pipe(Schema.toStandardSchemaV1),
    },
    ack: {
      input: Schema.Struct({
        sessionID: Schema.String,
        directory: Schema.String,
        activeSessionID: Schema.String,
      }).pipe(Schema.toStandardSchemaV1),
      output: Empty,
    },
    status: {
      input: Empty,
      output: Schema.Struct({ acks: Schema.Array(Ack) }).pipe(Schema.toStandardSchemaV1),
    },
  },
  events: {
    navigate: {
      schema: Schema.Struct({
        sessionID: Schema.String,
        directory: Schema.String,
        at: Schema.Number,
      }).pipe(Schema.toStandardSchemaV1),
    },
  },
})
