import type { ViewProps } from 'react-native';

export type NativeChatMessage = {
  id: string;
  /** Persisted transport id. `id` may remain a stable optimistic UI key. */
  sourceMessageId?: string | null;
  text: string;
  mine: boolean;
  kind?: 'text' | 'file' | 'system' | 'unread' | 'placeholder';
  sender?: string | null;
  /** Stable identity id of the message author (avatar tap → profile). */
  senderIdentityId?: string | null;
  time?: string | null;
  status?: string | null;
  quoteSender?: string | null;
  quotePreview?: string | null;
  quoteTime?: string | null;
  /** Original message id; native quote tap scrolls to this row when loaded. */
  quoteMessageId?: string | null;
  fileName?: string | null;
  fileGlyph?: string | null;
  /** One-shot L/R slide when the row first appears. */
  animateEnter?: boolean;
  /** Group chrome: show avatar beside bubble. */
  showAvatar?: boolean;
  avatarLabel?: string | null;
  /** Local avatar pack id (1..3) — maps to R.drawable.avatar_{n}. */
  avatarId?: number;
  /** Local file:// uri of a ready image to render inline in the bubble. */
  imageUri?: string | null;
  /** Stable local attachment id used for a persisted native first-paint thumbnail. */
  mediaFileId?: string | null;
  mediaWidth?: number;
  mediaHeight?: number;
  /** Local file:// uri for non-image files (open / video frame). */
  fileUri?: string | null;
  /** Optional subtitle under file name (size / type). */
  fileSubtitle?: string | null;
  /** Outgoing app-storage copy progress from 0 to 1. */
  fileProgress?: number | null;
  /** File mime type (e.g. "image/png"). */
  fileMime?: string | null;
  /** "image" | "video" | "audio" | "file". */
  mediaKind?: string | null;
  /** Cached JPEG/PNG poster for a local video file. */
  videoPosterUri?: string | null;
};

export type ChatThreadViewProps = ViewProps & {
  nativeWindow?: boolean;
  nativeSessionId?: number;
  onNativeOpenChat?: (event: { nativeEvent: { conversationId: string; title: string } }) => void;
  onNativeProfileAction?: (event: { nativeEvent: {
    requestId: string; action: string; targetId: string; group: boolean; nickname?: string;
  } }) => void;
  onNativeWindowOpened?: () => void;
  onNativeWindowClosed?: () => void;
  /** JSON configuration for Android's SQLite-backed native chat session. */
  nativeSessionConfig?: string | null;
  headerTitle?: string;
  headerSubtitle?: string;
  headerAvatarId?: number;
  headerBackground?: string;
  headerWarning?: boolean;
  messages: NativeChatMessage[];
  placeholder?: string;
  /** Centered explanation shown when the native message list is empty or unavailable. */
  statusText?: string | null;
  sendLabel?: string;
  replyPreview?: string | null;
  /** Native outbound message reply snapshot. */
  replyToJson?: string | null;
  /** Draft restored only when restoreDraftNonce changes (for failed sends). */
  restoreDraftText?: string;
  restoreDraftNonce?: number;
  backgroundColor?: string;
  bubbleMine?: string;
  bubbleTheirs?: string;
  bubbleMineText?: string;
  bubbleTheirsText?: string;
  composerBackground?: string;
  composerField?: string;
  tint?: string;
  textOnAccent?: string;
  textColor?: string;
  textSecondary?: string;
  senderColor?: string;
  borderColor?: string;
  disabled?: boolean;
  attachEnabled?: boolean;
  /** Increment to force native composer focus + IME (e.g. after Reply). */
  focusNonce?: number;
  /** Group thread: always show avatars + peer sender labels. */
  groupMode?: boolean;
  /** Unread count driving the native "{n} unread ↓" chip above Send. */
  unreadCount?: number;
  /** Row id (unread separator / first-unread) to align on first paint. */
  scrollToMessageId?: string | null;
  /** Where to place `scrollToMessageId`; "quote" uses the reading-point anchor. */
  scrollAlign?: 'top' | 'bottom' | 'end' | 'quote' | 'auto' | 'auto-unread' | null;
  /** Force short-history top alignment (else native auto-detects). */
  alignTop?: boolean;
  /** Increment on send to pin the sheet to the newest row (measured shift). */
  pinToEndNonce?: number;
  /** Stable row id the one-shot tail pin must wait for before consuming. */
  pinToEndMessageId?: string | null;
  /**
   * Soft-keyboard height in dp from react-native-keyboard-controller.
   * Native converts to px for MIUI animation-frame assist; Pixel prefers WindowInsets.
   */
  keyboardHeight?: number;
  onSend?: (event: { nativeEvent: { text: string } }) => void;
  onHeaderBack?: () => void;
  onHeaderProfile?: (event: { nativeEvent: { x: number; y: number; width: number; height: number; avatarId?: number } }) => void;
  onHeaderMenu?: (event: { nativeEvent: { x: number; y: number; width: number; height: number } }) => void;
  onAttach?: (event: {
    nativeEvent: {
      action?: 'asset' | 'camera' | 'audio' | 'file' | 'gallery' | 'video_gallery';
      uri?: string;
      name?: string;
      mimeType?: string;
      size?: number;
      width?: number;
      height?: number;
    };
  }) => void;
  onLongPress?: (event: {
    nativeEvent: {
      id: string;
      action?: string;
      preview?: string;
      /** Native row snapshot for forwarding; avoids a JS/SQLite lookup. */
      text?: string;
      kind?: string;
      fileUri?: string;
      fileName?: string;
      fileMime?: string;
      mediaKind?: string;
      x: number;
      y: number;
      width: number;
      height: number;
    };
  }) => void;
  /** Inline image bubble tapped — screen-space origin drives the shared-element viewer. */
  onImagePress?: (event: {
    nativeEvent: {
      id: string;
      uri: string;
      x: number;
      y: number;
      width: number;
      height: number;
      /** Native already opened immersive Dialog — skip JS ChatImageViewer. */
      nativeHandled?: boolean;
    };
  }) => void;
  /** Cited message is older than native's loaded page; JS should hydrate it. */
  onQuotePress?: (event: { nativeEvent: { messageId: string } }) => void;
  /** Avatar tapped — open the author's profile (self or peer). */
  onAvatarPress?: (event: { nativeEvent: {
    identityId: string; messageId?: string; avatarId?: number;
    x?: number; y?: number; width?: number; height?: number;
  } }) => void;
  onClearReply?: (event: { nativeEvent: Record<string, never> }) => void;
  onStartReached?: (event: { nativeEvent: Record<string, never> }) => void;
  /** Fires once the initial native list state has completed a pre-draw pass. */
  onInitialLayoutReady?: () => void;
  /** Keep the initial-layout event gated until the first message snapshot is ready. */
  transitionReady?: boolean;
  /** Allows the Android route to fall back to JS rows if native SQLite cannot open. */
  onNativeSessionError?: (event: { nativeEvent: { conversationId: string; message: string; code?: string } }) => void;
  onNativeSendCommitted?: (event: { nativeEvent: { messageId: string } }) => void;
  onNativeSendError?: (event: { nativeEvent: { message: string } }) => void;
  /** Native unread chip tapped — JS may clear its unread state. */
  onUnreadJump?: (event: { nativeEvent: Record<string, never> }) => void;
  /** Recycler crossed the bottom edge (chip visibility mirror). */
  onAtBottomChange?: (event: { nativeEvent: {
    atBottom: boolean;
    /** True only after the real first unread/tail anchor has completed. */
    initialPositionResolved?: boolean;
  } }) => void;
};
