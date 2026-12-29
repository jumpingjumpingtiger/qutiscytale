import { useCallback } from 'react';
import { router, type Href } from 'expo-router';
import type { SQLiteDatabase } from 'expo-sqlite';
import { AppAlert as Alert } from '@/components/app-alert';
import { repo } from '@/db/repository';
import { getChatFileProgress, hydrateChatFileProgress, parseChatFileDescriptor } from '@/services/chat-files';
import { openLocalFile, saveLocalFile, shareLocalFile } from '@/services/chat-media-actions';
import { stageProfileForwardBatch } from '@/services/profile-forward-batch';

export type NativeProfileMediaAction = { id: string; action?: string; uri?: string; mime?: string; fileName?: string };
/** Media commands from Brief need no mounted Chat business screen. */
export function useNativeProfileMediaActions(db: SQLiteDatabase | null) {
  return useCallback(async (event: NativeProfileMediaAction) => {
    try {
      let uri = event.uri;
      let name = event.fileName ?? 'Attachment';
      let mime = event.mime ?? 'application/octet-stream';
      if (!uri) {
        const nativeMessage = await repo.getMessageNative(event.id);
        const message = nativeMessage !== undefined ? nativeMessage : db ? await repo.getMessage(db, event.id) : null;
        const descriptor = parseChatFileDescriptor(message?.plaintext);
        if (!message || !descriptor) throw new Error('Attachment is no longer available');
        await hydrateChatFileProgress(db, [message.messageId]);
        const progress = getChatFileProgress(descriptor.fileId);
        uri = progress?.localUri ?? progress?.previewUri ?? undefined;
        name = descriptor.fileName; mime = descriptor.mime;
      }
      if (!uri) throw new Error('This attachment is not stored on this device yet');
      if (event.action === 'forward') {
        const token = stageProfileForwardBatch([{ uri, name, mime }]);
        router.push({ pathname: '/share-targets', params: { attachmentBatch: token, title: `Forward ${name}` } } as unknown as Href);
      } else if (event.action === 'save') {
        await saveLocalFile(uri, name);
        Alert.alert('Saved', 'Saved to gallery / Files.');
      } else if (event.action === 'share') await shareLocalFile(uri, name);
      else await openLocalFile(uri, name);
    } catch (error) {
      Alert.alert('Attachment action failed', error instanceof Error ? error.message : String(error));
    }
  }, [db]);
}
