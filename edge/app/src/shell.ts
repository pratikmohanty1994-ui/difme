// Android's shell (android/bank/MainActivity.kt) says how much of the page the status and navigation bars cover.
export function insets(): void {
  const shell = window as unknown as { DifmeShell?: { insets(): string }; difmeInsets?: (top: number, bottom: number) => void };
  shell.difmeInsets = (top, bottom) => {
    document.documentElement.style.setProperty("--safe-top", `${top}px`);
    document.documentElement.style.setProperty("--safe-bottom", `${bottom}px`);
  };
  const [top, bottom] = (shell.DifmeShell?.insets() ?? "").split(",").map(Number);
  if (top !== undefined && bottom !== undefined) shell.difmeInsets(top, bottom);
}

/** What Android's Back does inside the page: true when there was something to go back to; otherwise the app is left. */
export function onBack(back: () => boolean): void {
  (window as unknown as { difmeBack?: () => boolean }).difmeBack = back;
}
