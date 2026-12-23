import Ajv2020, { type ValidateFunction } from 'ajv/dist/2020'
import addFormats from 'ajv-formats'
import requestSchema from '../../../contracts/dashboard.review-request.schema.json'
import responseSchema from '../../../contracts/dashboard.review-response.schema.json'
import snapshotSchema from '../../../contracts/dashboard.snapshot.schema.json'
import streamSchema from '../../../contracts/dashboard.stream-message.schema.json'
import type { ReviewRequest, ReviewResponse, Snapshot, StreamMessage } from './types'

export const SCHEMA_VERSION = '1.0'

/** 받은 데이터가 계약을 위반했을 때 발생한다. version은 재시도로 해결되지 않는다. */
export class ContractError extends Error {
  constructor(readonly kind: 'version' | 'schema', message: string) {
    super(message)
    this.name = 'ContractError'
  }
}

const ajv = new Ajv2020({ allErrors: true, strict: false })
addFormats(ajv)
const snapshotValidator = ajv.compile(snapshotSchema)
const requestValidator = ajv.compile(requestSchema)
const responseValidator = ajv.compile(responseSchema)
ajv.addSchema(streamSchema)

const messageDefs = {
  system_status: 'systemStatusMessage',
  sensor_status: 'sensorStatusMessage',
  score_update: 'scoreUpdateMessage',
  event_upsert: 'eventUpsertMessage',
  event_closed: 'eventClosedMessage',
  heartbeat: 'heartbeatMessage',
  error: 'errorMessage',
} as const
export const MESSAGE_TYPES = Object.keys(messageDefs) as StreamMessage['type'][]

function check<T>(name: string, validate: ValidateFunction, data: unknown): T {
  if (typeof data === 'object' && data !== null && 'schema_version' in data && data.schema_version !== SCHEMA_VERSION) {
    throw new ContractError('version', `${name}: 지원하지 않는 schema_version ${JSON.stringify(data.schema_version)}`)
  }
  if (!validate(data)) {
    const detail = (validate.errors ?? [])
      .slice(0, 3)
      .map((e) => `${e.instancePath || '/'} ${e.message}${e.params.additionalProperty ? ` (${e.params.additionalProperty})` : ''}`)
      .join('; ')
    throw new ContractError('schema', `${name}: ${detail}`)
  }
  return data as T
}

export const parseSnapshot = (data: unknown) => check<Snapshot>('snapshot', snapshotValidator, data)
export const parseReviewRequest = (data: unknown) => check<ReviewRequest>('review request', requestValidator, data)
export const parseReviewResponse = (data: unknown) => check<ReviewResponse>('review response', responseValidator, data)

export function parseMessage(data: unknown): StreamMessage {
  // oneOf 전체 대신 type에 해당하는 정의로 검증해야 오류 원인을 읽을 수 있다.
  const type = (data as { type?: unknown } | null)?.type
  const def = typeof type === 'string' && Object.hasOwn(messageDefs, type) ? messageDefs[type as keyof typeof messageDefs] : null
  const validate = ajv.getSchema(def ? `${streamSchema.$id}#/$defs/${def}` : streamSchema.$id)!
  return check<StreamMessage>(`stream(${String(type)})`, validate as ValidateFunction, data)
}
