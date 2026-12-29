import FilesScreenCore from '@/features/me/files-screen-core';

export default function FilesScreen({ autoPull }: { autoPull?: string } = {}) {
  return <FilesScreenCore db={null} hostedAutoPull={autoPull} />;
}
