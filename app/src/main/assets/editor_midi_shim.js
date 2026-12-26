(function () {
  if (window.__harborMidiInstalled) return;
  window.__harborMidiInstalled = true;

  function toBase64(bytes) {
    let bin = "";
    const chunk = 0x8000;
    for (let i = 0; i < bytes.length; i += chunk) {
      bin += String.fromCharCode.apply(null, bytes.subarray(i, i + chunk));
    }
    return btoa(bin);
  }

  function fromBase64(b64) {
    const bin = atob(b64);
    const out = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
    return out;
  }

  class SimpleEventTarget {
    constructor() {
      this._listeners = Object.create(null);
    }
    addEventListener(type, fn) {
      if (typeof fn !== "function") return;
      (this._listeners[type] ||= new Set()).add(fn);
    }
    removeEventListener(type, fn) {
      if (this._listeners[type]) this._listeners[type].delete(fn);
    }
    dispatchEvent(ev) {
      const handler = this["on" + ev.type];
      if (typeof handler === "function") {
        try { handler.call(this, ev); } catch (e) { console.error(e); }
      }
      const set = this._listeners[ev.type];
      if (set) {
        for (const fn of Array.from(set)) {
          try { fn.call(this, ev); } catch (e) { console.error(e); }
        }
      }
      return true;
    }
  }

  class HarborMIDIPort extends SimpleEventTarget {
    constructor(info, type) {
      super();
      this.id = info.id;
      this.name = info.name;
      this.manufacturer = info.manufacturer || "M-VAVE";
      this.version = "1.0";
      this.type = type;
      this.state = "connected";
      this.connection = "open";
      this.onstatechange = null;
    }
    open() {
      this.connection = "open";
      return Promise.resolve(this);
    }
    close() {
      this.connection = "closed";
      return Promise.resolve(this);
    }
  }

  class HarborMIDIInput extends HarborMIDIPort {
    constructor(info) {
      super(info, "input");
      this.onmidimessage = null;
    }
  }

  class HarborMIDIOutput extends HarborMIDIPort {
    constructor(info) {
      super(info, "output");
    }
    send(data, timestamp) {
      if (!data) return;
      const bytes = data instanceof Uint8Array ? data : new Uint8Array(Array.from(data));
      if (window.HarborMidi && typeof window.HarborMidi.postMessage === "function") {
        window.HarborMidi.postMessage(JSON.stringify({
          type: "send",
          portId: this.id,
          data: toBase64(bytes),
          timestamp: timestamp || 0
        }));
      }
    }
    clear() {}
  }

  class HarborMIDIAccess extends SimpleEventTarget {
    constructor(sysex) {
      super();
      this.sysexEnabled = !!sysex;
      this.inputs = new Map();
      this.outputs = new Map();
      this.onstatechange = null;
    }
  }

  const activeAccesses = new Set();
  let currentPorts = []; // [{ id, name, manufacturer }]

  function syncAccessPorts(access, ports) {
    const nextIds = new Set(ports.map((p) => p.id));
    for (const [id, inp] of Array.from(access.inputs.entries())) {
      if (!nextIds.has(id)) {
        inp.state = "disconnected";
        inp.connection = "closed";
        access.inputs.delete(id);
        access.dispatchEvent({ type: "statechange", port: inp, target: access });
      }
    }
    for (const [id, out] of Array.from(access.outputs.entries())) {
      if (!nextIds.has(id)) {
        out.state = "disconnected";
        out.connection = "closed";
        access.outputs.delete(id);
        access.dispatchEvent({ type: "statechange", port: out, target: access });
      }
    }
    for (const info of ports) {
      const existingIn = access.inputs.get(info.id);
      if (!existingIn || existingIn.name !== info.name) {
        if (existingIn) {
          existingIn.state = "disconnected";
          existingIn.connection = "closed";
          access.dispatchEvent({ type: "statechange", port: existingIn, target: access });
        }
        const inp = new HarborMIDIInput(info);
        access.inputs.set(info.id, inp);
        access.dispatchEvent({ type: "statechange", port: inp, target: access });
      }
      const existingOut = access.outputs.get(info.id);
      if (!existingOut || existingOut.name !== info.name) {
        if (existingOut) {
          existingOut.state = "disconnected";
          existingOut.connection = "closed";
          access.dispatchEvent({ type: "statechange", port: existingOut, target: access });
        }
        const out = new HarborMIDIOutput(info);
        access.outputs.set(info.id, out);
        access.dispatchEvent({ type: "statechange", port: out, target: access });
      }
    }
  }

  function handleNativeMessage(raw) {
    let msg;
    try { msg = JSON.parse(raw); } catch (_) { return; }
    if (msg.type === "ports") {
      currentPorts = Array.isArray(msg.ports) ? msg.ports : [];
      for (const acc of activeAccesses) syncAccessPorts(acc, currentPorts);
    } else if (msg.type === "midi") {
      const bytes = fromBase64(msg.data || "");
      const now = performance.now();
      for (const acc of activeAccesses) {
        const inp = acc.inputs.get(msg.portId);
        if (inp && inp.connection !== "closed") {
          inp.dispatchEvent({
            type: "midimessage",
            data: bytes,
            timeStamp: now,
            receivedTime: now,
            target: inp,
            currentTarget: inp
          });
        }
      }
    }
  }

  function bindBridge() {
    if (window.HarborMidi && !window.__harborMidiBound) {
      window.__harborMidiBound = true;
      window.HarborMidi.onmessage = function (ev) {
        handleNativeMessage(ev.data);
      };
      window.HarborMidi.postMessage(JSON.stringify({ type: "ready" }));
    }
  }

  bindBridge();

  navigator.requestMIDIAccess = function (options) {
    bindBridge();
    const sysex = !!(options && options.sysex);
    const acc = new HarborMIDIAccess(sysex);
    activeAccesses.add(acc);
    for (const info of currentPorts) {
      acc.inputs.set(info.id, new HarborMIDIInput(info));
      acc.outputs.set(info.id, new HarborMIDIOutput(info));
    }
    if (window.HarborMidi && typeof window.HarborMidi.postMessage === "function") {
      window.HarborMidi.postMessage(JSON.stringify({ type: "request", sysex: sysex }));
    }
    return Promise.resolve(acc);
  };

  // Intercept <a download href="blob:..."> exports so Android SAF can save backups/patches.
  const blobRegistry = new Map();
  const origCreateObjectURL = URL.createObjectURL.bind(URL);
  URL.createObjectURL = function (obj) {
    const url = origCreateObjectURL(obj);
    if (obj instanceof Blob) blobRegistry.set(url, obj);
    return url;
  };
  const origRevokeObjectURL = URL.revokeObjectURL.bind(URL);
  URL.revokeObjectURL = function (url) {
    setTimeout(() => blobRegistry.delete(url), 5000);
    return origRevokeObjectURL(url);
  };

  document.addEventListener("click", function (ev) {
    const a = ev.target && ev.target.closest ? ev.target.closest("a[download]") : null;
    if (!a || !a.href || !a.href.startsWith("blob:")) return;
    const blob = blobRegistry.get(a.href);
    if (!blob || !window.HarborMidi || typeof window.HarborMidi.postMessage !== "function") return;
    ev.preventDefault();
    const filename = a.getAttribute("download") || "fm1-export.bin";
    const mime = blob.type || "application/octet-stream";
    const reader = new FileReader();
    reader.onloadend = function () {
      const res = typeof reader.result === "string" ? reader.result : "";
      const b64 = res.indexOf(",") >= 0 ? res.slice(res.indexOf(",") + 1) : res;
      window.HarborMidi.postMessage(JSON.stringify({
        type: "download",
        filename: filename,
        mime: mime,
        data: b64
      }));
    };
    reader.readAsDataURL(blob);
  }, true);
})();
