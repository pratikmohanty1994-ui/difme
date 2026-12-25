// Hands the microphone's samples to the page, 100 ms at a time.
registerProcessor("om-mic", class extends AudioWorkletProcessor {
  part = new Float32Array(1600);
  at = 0;
  process([input]) {
    for (const x of input[0] ?? []) {
      this.part[this.at++] = x;
      if (this.at === this.part.length) { this.port.postMessage(this.part.slice()); this.at = 0; }
    }
    return true;
  }
});
