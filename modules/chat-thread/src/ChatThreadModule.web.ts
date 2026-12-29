import { NativeModule, registerWebModule } from 'expo';

class ChatThreadModule extends NativeModule {
  // Android-only native view module — web stub.
}

export default registerWebModule(ChatThreadModule, 'ChatThread');
