// Presents the app's native Bluetooth connection as the serial port the test page expects.
const bridge = (() => {
  let pick, opening, stream, id = 0;
  const port = {
    open: () => new Promise((resolve, reject) => {
      const mine = ++id;
      const readable = new ReadableStream({ start: c => { stream = c; } });
      opening = { resolve, reject };
      port.readable = readable;
      port.writable = { getWriter: () => ({
        write: async bytes => {
          const error = Android.write(Array.from(bytes, b => b.toString(16).padStart(2, '0')).join('').toUpperCase());
          if (error) throw new Error(error);
        },
        releaseLock() {}
      }) };
      Android.open(port.address, mine);
    }),
    close: async () => { id++; Android.close(); }
  };
  Object.defineProperty(navigator, 'serial', { configurable: true, value: {
    requestPort: () => new Promise((resolve, reject) => { pick = { resolve, reject }; Android.pick(); })
  } });
  Object.defineProperty(navigator, 'clipboard', { configurable: true, value: {
    writeText: async t => Android.copy(t)
  } });
  return {
    saved(message) {
      document.getElementById('status').textContent = message;
    },
    picked(address, error) {
      if (!address) return pick?.reject(new Error(error));
      port.address = address;
      pick?.resolve(port);
    },
    opened(from, error) {
      if (from !== id || !opening) return;
      error ? opening.reject(new Error(error)) : opening.resolve();
      opening = null;
    },
    data(from, base64) {
      if (from === id) try { stream.enqueue(Uint8Array.from(atob(base64), c => c.charCodeAt(0))); } catch {}
    },
    closed(from) {
      if (from === id) try { stream.close(); } catch {}
    }
  };
})();
