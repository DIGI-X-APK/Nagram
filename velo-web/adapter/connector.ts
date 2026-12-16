/*
 * VeloGram adapter: drop-in replacement for src/api/gramjs/worker/connector.ts
 * (telegram-tt @ 37a8b9b, GPL-3.0-or-later — see LICENSE in the tt tree).
 *
 * No Web Worker, no GramJS: every callApi() becomes POST /call
 * {account, method, args} to the laptop server (velo-web/serve.py), which
 * translates tt Api methods <-> phone API (CONTRACT.md). Updates arrive over
 * SSE GET /updates?account=N. Media comes from the media origin
 * (window.__VELO__.mediaBase, separate port so downloads never share the
 * browser connection pool with text/API calls) as blobs with Range support.
 *
 * Unknown methods resolve undefined + console.warn (the stub mechanism).
 * connectionStateBroken is NEVER emitted: a transient phone disconnect is
 * connectionStateConnecting, so the UI never signs out.
 */

import type { TypedBroadcastChannel } from '../../../util/browser/multitab';
import type { ApiError, ApiInitialArgs, ApiOnProgress, OnApiUpdate } from '../../types';
import type { LocalDb } from '../localDb';
import type { MethodArgs, MethodResponse, Methods } from '../methods/types';
import type { ThenArg } from './types';

import Deferred from '../../../util/Deferred';
import { getCurrentTabId, subscribeToMasterChange } from '../../../util/establishMultitabRole';
import generateUniqueId from '../../../util/generateUniqueId';
import { ACCOUNT_SLOT, DATA_BROADCAST_CHANNEL_NAME } from '../../../util/multiaccount';

type RequestState = {
  messageId: string;
  resolve: AnyToVoidFunction;
  reject: AnyToVoidFunction;
  callback?: AnyToVoidFunction;
};

type EnsurePromise<T> = Promise<Awaited<T>>;

interface VeloAccount {
  account: number;
  user_id: number;
  name?: string;
  phone?: string;
  username?: string;
  flag?: string;
  country?: string;
  used?: boolean;
  unread_total?: number;
  has_photo?: boolean;
}

interface VeloBootstrap {
  phoneBase: string;
  mediaBase?: string;
  mock?: boolean;
  accounts: VeloAccount[];
}

declare global {
  interface Window {
    __VELO__?: VeloBootstrap;
  }
}

const ACCOUNT = Math.max(0, (ACCOUNT_SLOT || 1) - 1);
const NO_QUEUE_BEFORE_INIT = new Set(['destroy']);
// Handled locally, never sent to the laptop server.
const LOCAL_NOOP = new Set([
  'destroy', 'disconnect', 'setLanguageCode', 'setOpenedChannelIds',
  'requestChannelDifference', 'broadcastLocalDbUpdateFull',
  'abortChatRequests', 'abortRequestGroup', 'registerDevice',
  'providePhoneNumber', 'provideAuthCode', 'providePassword',
  'restartAuth', 'restartAuthWithQrCode', 'checkAuthCode',
]);

let updateCallback: OnApiUpdate;
let isInited = false;
let isMasterTab = true;
let eventSource: EventSource | undefined;
let savedLocalDb = createSavedLocalDb();

const requestStates = new Map<string, RequestState>();
const requestStatesByCallback = new Map<AnyToVoidFunction, RequestState>();
let apiRequestsQueue: { fnName: any; args: any; deferred: Deferred<any> }[] = [];
let localApiRequestsQueue: { fnName: any; args: any; deferred: Deferred<any> }[] = [];

subscribeToMasterChange((isMasterTabNew) => {
  isMasterTab = isMasterTabNew;
});

const channel = new BroadcastChannel(DATA_BROADCAST_CHANNEL_NAME) as TypedBroadcastChannel;

function velo(): VeloBootstrap {
  return window.__VELO__ || { phoneBase: '', accounts: [] };
}

function createSavedLocalDb(): LocalDb {
  return {
    chats: {},
    users: {},
    documents: {},
    stickerSets: {},
    photos: {},
    webDocuments: {},
    commonBoxState: {},
    channelPtsById: {},
  };
}

export function updateLocalDb(name: keyof LocalDb, prop: string, value: any) {
  savedLocalDb[name][prop] = value;
}

export function updateFullLocalDb(initial: LocalDb) {
  Object.assign(savedLocalDb, initial);
}

export function setShouldEnableDebugLog(_value: boolean) {
  return Promise.resolve();
}

export function initApiOnMasterTab(initialArgs: ApiInitialArgs) {
  channel.postMessage({
    type: 'initApi',
    token: getCurrentTabId(),
    initialArgs,
  });
}

export function initApi(onUpdate: OnApiUpdate, initialArgs: ApiInitialArgs) {
  updateCallback = onUpdate;

  if (!isMasterTab) {
    initApiOnMasterTab(initialArgs);
    return Promise.resolve();
  }

  return (async () => {
    // Lifecycle order required by sync.ts: current user -> auth ready ->
    // connection ready -> api ready. Sync starts only when both are ready.
    const current = await callServer('fetchCurrentUser', []).catch(() => undefined);
    if (current?.currentUser) {
      onUpdate({
        '@type': 'updateCurrentUser',
        currentUser: current.currentUser,
        currentUserFullInfo: current.currentUserFullInfo || {},
      });
    }
    onUpdate({
      '@type': 'updateSession',
      sessionData: { mainDcId: 2, keys: {} },
    } as any);
    onUpdate({
      '@type': 'updateAuthorizationState',
      authorizationState: 'authorizationStateReady',
    });
    onUpdate({
      '@type': 'updateConnectionState',
      connectionState: 'connectionStateReady',
    });
    onUpdate({ '@type': 'updateApiReady' });

    openUpdatesStream();

    isInited = true;
    const queued = apiRequestsQueue;
    apiRequestsQueue = [];
    queued.forEach((request) => {
      callApi(request.fnName, ...request.args)
        .then(request.deferred.resolve)
        .catch(request.deferred.reject);
    });
    const queuedLocal = localApiRequestsQueue;
    localApiRequestsQueue = [];
    queuedLocal.forEach((request) => {
      callApiLocal(request.fnName, ...request.args)
        .then(request.deferred.resolve)
        .catch(request.deferred.reject);
    });
  })();
}

function openUpdatesStream() {
  eventSource?.close();
  const source = new EventSource(`/updates?account=${ACCOUNT}`);
  eventSource = source;
  let wasDisconnected = false;

  let lastSyncAt = 0;
  source.addEventListener('update', (event) => {
    try {
      const update = JSON.parse(event.data);
      // velo33: hard throttle — requestSync storms caused constant
      // "updating" in velo32. At most one resync per 30 s.
      if (update['@type'] === 'requestSync') {
        if (Date.now() - lastSyncAt < 30000) return;
        lastSyncAt = Date.now();
      }
      updateCallback(update);
    } catch (err) {
      // eslint-disable-next-line no-console
      console.warn('[velo] bad update payload', err);
    }
  });
  source.addEventListener('ready', () => {
    if (wasDisconnected) {
      wasDisconnected = false;
      updateCallback({
        '@type': 'updateConnectionState',
        connectionState: 'connectionStateReady',
      });
      // Resync only after a real outage, throttled like above.
      if (Date.now() - lastSyncAt >= 30000) {
        lastSyncAt = Date.now();
        updateCallback({ '@type': 'requestSync' } as any);
      }
    }
  });
  source.addEventListener('phone_unreachable', () => {
    wasDisconnected = true;
    updateCallback({
      '@type': 'updateConnectionState',
      connectionState: 'connectionStateConnecting',
    });
  });
  source.onerror = () => {
    // EventSource reconnects by itself. Never connectionStateBroken:
    // that signs the account out (apiUpdaters/initial.ts).
    wasDisconnected = true;
    updateCallback({
      '@type': 'updateConnectionState',
      connectionState: 'connectionStateConnecting',
    });
  };
}

export function closeApi(shouldClearLocalDb: boolean): Promise<boolean> {
  eventSource?.close();
  eventSource = undefined;
  isInited = false;
  requestStates.forEach(({ resolve }) => resolve(undefined));
  requestStates.clear();
  requestStatesByCallback.clear();
  [...localApiRequestsQueue, ...apiRequestsQueue]
    .forEach(({ deferred }) => deferred.resolve(undefined));
  localApiRequestsQueue = [];
  apiRequestsQueue = [];
  if (shouldClearLocalDb) savedLocalDb = createSavedLocalDb();
  return Promise.resolve(true);
}

export async function reconnectApi() {
  if (!await closeApi(false)) return;
  updateCallback({ '@type': 'requestReconnectApi' } as any);
}

export function callApiOnMasterTab(payload: any) {
  channel.postMessage({
    type: 'callApi',
    token: getCurrentTabId(),
    ...payload,
  });
}

export function callApiLocal<T extends keyof Methods>(
  fnName: T, ...args: MethodArgs<T>
): EnsurePromise<MethodResponse<T>> {
  if (!isInited) {
    if (NO_QUEUE_BEFORE_INIT.has(fnName)) {
      return Promise.resolve(undefined) as EnsurePromise<MethodResponse<T>>;
    }
    const deferred = new Deferred();
    localApiRequestsQueue.push({ fnName, args, deferred });
    return deferred.promise as EnsurePromise<MethodResponse<T>>;
  }
  return dispatch(fnName, args) as EnsurePromise<MethodResponse<T>>;
}

export function callApi<T extends keyof Methods>(
  fnName: T, ...args: MethodArgs<T>
): EnsurePromise<MethodResponse<T>> {
  if (!isInited && isMasterTab) {
    if (NO_QUEUE_BEFORE_INIT.has(fnName)) {
      return Promise.resolve(undefined) as EnsurePromise<MethodResponse<T>>;
    }
    const deferred = new Deferred();
    apiRequestsQueue.push({ fnName, args, deferred });
    return deferred.promise as EnsurePromise<MethodResponse<T>>;
  }
  if (!isMasterTab) {
    return makeRequestToMaster({ name: fnName, args }) as EnsurePromise<MethodResponse<T>>;
  }
  return dispatch(fnName, args) as EnsurePromise<MethodResponse<T>>;
}

export function cancelApiProgress(progressCallback: ApiOnProgress) {
  progressCallback.isCanceled = true;
  const { messageId } = requestStatesByCallback.get(progressCallback) || {};
  if (!messageId) return;
  if (isMasterTab) {
    cancelApiProgressMaster(messageId);
  } else {
    channel.postMessage({
      type: 'cancelApiProgress',
      token: getCurrentTabId(),
      messageId,
    });
  }
}

const abortControllers = new Map<string, AbortController>();

export function cancelApiProgressMaster(messageId: string) {
  abortControllers.get(messageId)?.abort();
  abortControllers.delete(messageId);
}

export function handleMethodResponse(data: {
  messageId: string;
  response?: ThenArg<MethodResponse<keyof Methods>>;
  error?: Pick<ApiError, 'message' | 'code' | 'hasErrorKey'>;
}) {
  const requestState = requestStates.get(data.messageId);
  if (requestState) {
    if (data.error) {
      requestState.reject(data.error);
    } else {
      requestState.resolve(data.response);
    }
  }
}

export function handleMethodCallback(data: {
  messageId: string;
  callbackArgs: any[];
}) {
  requestStates.get(data.messageId)?.callback?.(...data.callbackArgs);
}

function makeRequestToMaster(message: {
  name: keyof Methods;
  args: MethodArgs<keyof Methods>;
}) {
  const messageId = generateUniqueId();
  const payload: any = { messageId, ...message };
  const requestState = { messageId } as RequestState;
  const promise = new Promise<MethodResponse<keyof Methods>>((resolve, reject) => {
    Object.assign(requestState, { resolve, reject });
  });
  if (typeof payload.args[1] === 'function') {
    payload.withCallback = true;
    const callback = payload.args.pop() as AnyToVoidFunction;
    requestState.callback = callback;
    requestStatesByCallback.set(callback, requestState);
  }
  requestStates.set(messageId, requestState);
  promise
    .catch(() => undefined)
    .finally(() => {
      requestStates.delete(messageId);
      if (requestState.callback) {
        requestStatesByCallback.delete(requestState.callback);
      }
    });
  callApiOnMasterTab(payload);
  return promise;
}

// ---------------------------------------------------------------------------
// Dispatch: local synthesis first, then the laptop server.
// ---------------------------------------------------------------------------

let localMessageCounter = 0;
const LOCAL_MESSAGES_LIMIT = 1000000;

function nextLocalId(lastMessageId = 0) {
  return lastMessageId + (++localMessageCounter / LOCAL_MESSAGES_LIMIT);
}

function currentUserId(): string {
  const account = velo().accounts.find((a) => a.account === ACCOUNT);
  return String(account?.user_id || '');
}

function buildLocalMessage(params: any) {
  const chat = params.chat || {};
  const content: any = {};
  if (params.text) {
    content.text = { text: params.text, entities: params.entities };
  }
  const attachment = params.attachment || params.attachments?.[0];
  if (attachment) {
    const isPhoto = (attachment.mimeType || '').startsWith('image/');
    const isVideo = (attachment.mimeType || '').startsWith('video/');
    if (isPhoto) {
      content.photo = {
        mediaType: 'photo', id: `local-${generateUniqueId()}`,
        date: Math.floor(Date.now() / 1000),
        sizes: [{
          type: 'x',
          width: attachment.quick?.width || attachment.sourceDimensions?.width || 800,
          height: attachment.quick?.height || attachment.sourceDimensions?.height || 600,
        }],
        blobUrl: attachment.blobUrl,
      };
    } else if (isVideo) {
      content.video = {
        mediaType: 'video', id: `local-${generateUniqueId()}`,
        mimeType: attachment.mimeType, duration: attachment.quick?.duration || 0,
        fileName: attachment.filename,
        width: attachment.quick?.width, height: attachment.quick?.height,
        size: attachment.size, blobUrl: attachment.blobUrl,
        supportsStreaming: true,
      };
    } else {
      content.document = {
        mediaType: 'document', id: `local-${generateUniqueId()}`,
        fileName: attachment.filename, size: attachment.size,
        mimeType: attachment.mimeType,
      };
    }
  }
  if (params.sticker) content.sticker = params.sticker;
  if (params.gif) content.video = params.gif;
  if (!Object.keys(content).length) content.text = { text: '' };
  const message: any = {
    id: nextLocalId(params.lastMessageId || 0),
    chatId: chat.id,
    content,
    date: Math.floor(Date.now() / 1000),
    isOutgoing: true,
    senderId: currentUserId(),
    sendingState: 'messageSendingStatePending',
  };
  if (params.replyInfo?.replyToMsgId) {
    message.replyInfo = { type: 'message', replyToMsgId: params.replyInfo.replyToMsgId };
  }
  return message;
}

async function dispatch(fnName: string, args: any[]): Promise<any> {
  const onProgress = typeof args[1] === 'function' ? args[1] : undefined;
  const params = args[0] || {};

  if (LOCAL_NOOP.has(fnName)) return undefined;
  if (fnName === 'fetchAppConfig') return undefined; // minimal-mode lever

  if (fnName === 'sendMessageLocal') {
    const message = buildLocalMessage(params);
    updateCallback({
      '@type': 'newMessage', chatId: message.chatId, id: message.id, message,
    } as any);
    return message;
  }
  if (fnName === 'forwardMessagesLocal') {
    const toChat = params.toChat || {};
    const localMessages = (params.messages || []).map((m: any) => {
      const local = {
        ...m,
        id: nextLocalId(params.lastMessageId || 0),
        chatId: toChat.id,
        date: Math.floor(Date.now() / 1000),
        isOutgoing: true,
        sendingState: 'messageSendingStatePending',
        forwardInfo: m.forwardInfo || {
          date: m.date, isChannelPost: false,
          fromId: m.senderId, fromChatId: undefined,
        },
      };
      updateCallback({
        '@type': 'newMessage', chatId: toChat.id, id: local.id, message: local,
      } as any);
      return local;
    });
    return {
      messageIds: (params.messages || []).map((m: any) => m.id),
      localMessages,
    };
  }
  if (fnName === 'sendMessage') {
    const localMessage = params.localMessage || await dispatch('sendMessageLocal', [params]);
    try {
      const message = await callServer('sendMessage', [stripLocal(params)], onProgress);
      if (message) {
        updateCallback({
          '@type': 'updateMessageSendSucceeded',
          chatId: localMessage.chatId, localId: localMessage.id, message,
        } as any);
      }
      return message;
    } catch (err: any) {
      updateCallback({
        '@type': 'updateMessageSendFailed',
        chatId: localMessage.chatId, localId: localMessage.id,
        error: err?.message || 'send failed',
      } as any);
      return undefined;
    }
  }
  if (fnName === 'forwardMessages' || fnName === 'forwardApiMessages') {
    const slice = params.forwardedLocalMessagesSlice
      || await dispatch('forwardMessagesLocal', [params]);
    const messages = await callServer(fnName, [{
      ...params,
      messages: undefined,
      forwardedLocalMessagesSlice: { messageIds: slice.messageIds },
    }]);
    (messages || []).forEach((message: any, i: number) => {
      const local = slice.localMessages[i];
      if (local) {
        updateCallback({
          '@type': 'updateMessageSendSucceeded',
          chatId: message.chatId, localId: local.id, message,
        } as any);
      }
    });
    return messages;
  }
  if (fnName === 'downloadMedia') {
    return downloadMedia(params, onProgress);
  }

  return callServer(fnName, args, onProgress);
}

function stripLocal(params: any) {
  const { localMessage, messageList, ...rest } = params;
  return rest;
}

// ---------------------------------------------------------------------------
// Transport
// ---------------------------------------------------------------------------

function findBlobs(value: any, path: string, out: { path: string; blob: Blob }[]) {
  if (!value || typeof value !== 'object') return;
  if (value instanceof Blob) {
    out.push({ path, blob: value });
    return;
  }
  if (Array.isArray(value)) {
    value.forEach((v, i) => findBlobs(v, `${path}.${i}`, out));
    return;
  }
  Object.entries(value).forEach(([k, v]) => findBlobs(v, path ? `${path}.${k}` : k, out));
}

function replaceBlobs(value: any, blobs: { path: string; blob: Blob }[]) {
  // Deep-clone JSON-safe, dropping Blob/File and functions.
  return JSON.parse(JSON.stringify(value, (_k, v) => (
    v instanceof Blob || typeof v === 'function' ? undefined : v
  )));
}

async function callServer(fnName: string, args: any[], onProgress?: any): Promise<any> {
  const blobs: { path: string; blob: Blob }[] = [];
  findBlobs(args, '', blobs);

  let response: Response;
  if (blobs.length) {
    const form = new FormData();
    form.append('account', String(ACCOUNT));
    form.append('method', fnName);
    form.append('args', JSON.stringify(replaceBlobs(args, blobs)));
    blobs.forEach(({ blob }, i) => {
      const filename = (blob as File).name || `upload-${i}`;
      form.append(i === 0 ? 'file' : `file${i}`, blob, filename);
    });
    response = await fetch('/call', { method: 'POST', body: form });
  } else {
    response = await fetch('/call', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        account: ACCOUNT,
        method: fnName,
        args: JSON.parse(JSON.stringify(args, (_k, v) => (
          typeof v === 'function' ? undefined : v
        ))),
      }),
    });
  }

  if (!response.ok) {
    throw Object.assign(new Error(`local server HTTP ${response.status}`), { code: response.status });
  }
  const data = await response.json();
  if (data.error) {
    throw Object.assign(new Error(data.error.message || 'phone error'), { code: data.error.code });
  }
  if (data.stub) {
    // eslint-disable-next-line no-console
    console.warn(`[velo] stubbed method: ${fnName}`);
    return undefined;
  }
  if (data._polls?.length) {
    updateCallback({ '@type': 'updateEntities', polls: data._polls } as any);
  }
  return data.result ?? undefined;
}

// Media: separate origin + hard concurrency cap, visible items first is
// tt's own queueing; here we only guarantee downloads cannot starve /call.
const MEDIA_CONCURRENCY = 4;
let mediaInFlight = 0;
const mediaWaiters: (() => void)[] = [];

async function acquireMediaSlot() {
  if (mediaInFlight < MEDIA_CONCURRENCY) {
    mediaInFlight++;
    return;
  }
  await new Promise<void>((resolve) => mediaWaiters.push(resolve));
  mediaInFlight++;
}

function releaseMediaSlot() {
  mediaInFlight--;
  mediaWaiters.shift()?.();
}

async function downloadMedia(
  params: { url: string; mediaFormat?: string; start?: number; end?: number },
  onProgress?: any,
) {
  const { url, start, end } = params;
  const mediaBase = velo().mediaBase || '';
  const target = `${mediaBase}/media?account=${ACCOUNT}&url=${encodeURIComponent(url)}`;
  const headers: Record<string, string> = {};
  if (start !== undefined || end !== undefined) {
    headers.Range = `bytes=${start || 0}-${end !== undefined ? end : ''}`;
  }
  await acquireMediaSlot();
  try {
    if (onProgress?.isCanceled) return undefined;
    const response = await fetch(target, { headers });
    if (!response.ok && response.status !== 206) return undefined;
    const arrayBuffer = await response.arrayBuffer();
    const contentRange = response.headers.get('Content-Range');
    const fullSize = contentRange
      ? Number(contentRange.split('/')[1])
      : Number(response.headers.get('Content-Length') || arrayBuffer.byteLength);
    const mimeType = response.headers.get('Content-Type') || 'application/octet-stream';
    onProgress?.(arrayBuffer.byteLength, fullSize);
    return {
      dataBlob: new Blob([arrayBuffer], { type: mimeType }),
      arrayBuffer,
      mimeType,
      fullSize,
    };
  } catch (err) {
    // eslint-disable-next-line no-console
    console.warn('[velo] downloadMedia failed', url, err);
    return undefined;
  } finally {
    releaseMediaSlot();
  }
}
