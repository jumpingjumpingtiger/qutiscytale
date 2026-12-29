import { useEffect, useState } from 'react';
import { Modal, ScrollView, StyleSheet, Text, View, type AlertButton } from 'react-native';

import { AppButton } from '@/components/ui';
import { Fonts, Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';

type AlertOptions = {
  cancelable?: boolean;
  onDismiss?: () => void;
};

type AlertRequest = {
  id: number;
  title: string;
  message?: string;
  buttons: AlertButton[];
  options?: AlertOptions;
};

type AlertListener = (alert: AlertRequest | null) => void;

let nextId = 1;
let activeAlert: AlertRequest | null = null;
const waitingAlerts: AlertRequest[] = [];
const listeners = new Set<AlertListener>();

function publishAlert() {
  listeners.forEach((listener) => listener(activeAlert));
}

function showAlert(request: Omit<AlertRequest, 'id'>) {
  const queued = { ...request, id: nextId++ };
  if (activeAlert) waitingAlerts.push(queued);
  else {
    activeAlert = queued;
    publishAlert();
  }
}

function dismissAlert(id: number) {
  if (activeAlert?.id !== id) return;
  const dismissed = activeAlert;
  activeAlert = waitingAlerts.shift() ?? null;
  dismissed.options?.onDismiss?.();
  publishAlert();
}

function subscribe(listener: AlertListener) {
  listeners.add(listener);
  listener(activeAlert);
  return () => {
    listeners.delete(listener);
  };
}

/** Drop-in themed replacement for React Native's platform-default Alert. */
export const AppAlert = {
  alert(title: string, message?: string, buttons?: AlertButton[], options?: AlertOptions) {
    showAlert({
      title,
      message,
      buttons: buttons?.length ? buttons : [{ text: 'OK' }],
      options,
    });
  },
};

export function AppAlertHost() {
  const theme = useTheme();
  const [alert, setAlert] = useState<AlertRequest | null>(activeAlert);

  useEffect(() => subscribe(setAlert), []);

  if (!alert) return null;

  const buttons = alert.buttons.length ? alert.buttons : [{ text: 'OK' }];
  const cancelButton = buttons.find((button) => button.style === 'cancel');
  const dismiss = (button?: AlertButton) => {
    try {
      button?.onPress?.();
    } finally {
      dismissAlert(alert.id);
    }
  };

  return (
    <Modal
      visible
      transparent
      animationType="fade"
      statusBarTranslucent
      onRequestClose={() => {
        if (alert.options?.cancelable === false) return;
        dismiss(cancelButton);
      }}>
      <View style={styles.backdrop}>
        <View style={[styles.dialog, { backgroundColor: theme.backgroundElement, borderColor: theme.border }]}>
          <View style={[styles.accent, { backgroundColor: theme.tint }]} />
          <ScrollView style={styles.copy} contentContainerStyle={styles.copyContent}>
            <Text style={[styles.title, { color: theme.text, fontFamily: Fonts.rounded }]}>{alert.title}</Text>
            {alert.message ? (
              <Text selectable style={[styles.message, { color: theme.textSecondary }]}>{alert.message}</Text>
            ) : null}
          </ScrollView>
          <View style={styles.actions}>
            {buttons.map((button, index) => {
              const label = button.text?.trim() || 'OK';
              const variant = button.style === 'destructive'
                ? 'danger'
                : button.style === 'cancel'
                  ? 'secondary'
                  : 'primary';
              return (
                <AppButton
                  key={`${alert.id}-${index}-${label}`}
                  title={label}
                  variant={variant}
                  style={styles.action}
                  onPress={() => dismiss(button)}
                />
              );
            })}
          </View>
        </View>
      </View>
    </Modal>
  );
}

const styles = StyleSheet.create({
  backdrop: {
    flex: 1,
    alignItems: 'center',
    justifyContent: 'center',
    padding: Spacing.four,
    backgroundColor: 'rgba(6, 12, 18, 0.48)',
  },
  dialog: {
    width: '100%',
    maxWidth: 400,
    maxHeight: '82%',
    overflow: 'hidden',
    borderWidth: StyleSheet.hairlineWidth,
    borderRadius: 22,
    boxShadow: '0 12px 32px rgba(0, 0, 0, 0.28)',
  },
  accent: { height: 4, width: '100%' },
  copy: { flexShrink: 1 },
  copyContent: { paddingHorizontal: Spacing.four, paddingTop: Spacing.four, paddingBottom: Spacing.two, gap: Spacing.two },
  title: { fontSize: 19, lineHeight: 25, fontWeight: '700' },
  message: { fontSize: 15, lineHeight: 22 },
  actions: { paddingHorizontal: Spacing.four, paddingTop: Spacing.one, paddingBottom: Spacing.four, gap: Spacing.two },
  action: { minHeight: 46, width: '100%' },
});
