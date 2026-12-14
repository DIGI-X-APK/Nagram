(function () {
  "use strict";
  var TZ = "__VELO_TZ__";
  var LANG = "__VELO_LANG__";
  var LANGS = __VELO_LANGS__;
  var UA = "__VELO_UA__";
  var SCR_W = __VELO_SCR_W__, SCR_H = __VELO_SCR_H__, DPR = __VELO_DPR__;
  var CORES = __VELO_CORES__, MEM = __VELO_MEM__;
  var GPU_V = "__VELO_GPU_VENDOR__", GPU_R = "__VELO_GPU_RENDERER__";
  var SEED = __VELO_SEED__;

  function rnd() {
    SEED = (SEED * 1103515245 + 12345) & 0x7fffffff;
    return SEED / 0x7fffffff;
  }
  function def(o, p, v) {
    try { Object.defineProperty(o, p, { get: function () { return v; }, configurable: true }); } catch (e) {}
  }
  function defv(o, p, v) {
    try { Object.defineProperty(o, p, { value: v, configurable: true, writable: true }); } catch (e) {}
  }

  try {
    var N = Navigator.prototype;
    def(N, "platform", "Linux armv8l");
    def(N, "vendor", "Google Inc.");
    def(N, "product", "Gecko");
    def(N, "productSub", "20030107");
    def(N, "language", LANG);
    def(N, "languages", LANGS);
    def(N, "hardwareConcurrency", CORES);
    def(N, "deviceMemory", MEM);
    def(N, "maxTouchPoints", 5);
    def(N, "webdriver", false);
    def(N, "cookieEnabled", true);
    def(N, "pdfViewerEnabled", false);
    def(N, "doNotTrack", null);
    def(N, "plugins", []);
    def(N, "mimeTypes", []);
    def(N, "appName", "Netscape");
    def(N, "appVersion", UA.replace(/^Mozilla\//, ""));
    def(N, "userAgent", UA);
    def(N, "userAgentData", {
      brands: [
        { brand: "Chromium", version: "__VELO_CHROME__" },
        { brand: "Google Chrome", version: "__VELO_CHROME__" },
        { brand: "Not?A_Brand", version: "24" }
      ],
      mobile: true,
      platform: "Android",
      getHighEntropyValues: function () {
        return Promise.resolve({
          architecture: "", bitness: "", model: "", platform: "Android",
          platformVersion: "__VELO_ANDROID__.0.0", uaFullVersion: "__VELO_CHROME__.0.0.0", wow64: false
        });
      },
      toJSON: function () { return { brands: this.brands, mobile: true, platform: "Android" }; }
    });
  } catch (e) {}

  try {
    var S = Screen.prototype;
    def(S, "width", SCR_W);
    def(S, "height", SCR_H);
    def(S, "availWidth", SCR_W);
    def(S, "availHeight", SCR_H - 24 * DPR);
    def(S, "colorDepth", 24);
    def(S, "pixelDepth", 24);
    def(window, "devicePixelRatio", DPR);
    def(window, "innerWidth", SCR_W);
    def(window, "innerHeight", SCR_H - 48 * DPR);
    def(window, "outerWidth", SCR_W);
    def(window, "outerHeight", SCR_H);
    def(Window.prototype, "innerWidth", SCR_W);
    def(Window.prototype, "innerHeight", SCR_H - 48 * DPR);
  } catch (e) {}

  try {
    var origDTF = Intl.DateTimeFormat;
    var origResolved = origDTF.prototype.resolvedOptions;
    var realTz = "";
    try { realTz = origResolved.call(new origDTF()).timeZone || ""; } catch (e) {}
    function offsetAt(ms) {
      try {
        var parts = new origDTF("en-US", { timeZone: TZ, hour12: false, year: "numeric", month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", second: "2-digit" }).formatToParts(new Date(ms));
        var m = {};
        for (var i = 0; i < parts.length; i++) m[parts[i].type] = parts[i].value;
        var asUTC = Date.UTC(+m.year, +m.month - 1, +m.day, (+m.hour) % 24, +m.minute, +m.second);
        return Math.round((ms - asUTC) / 60000);
      } catch (e) { return new Date(ms).getTimezoneOffset(); }
    }
    defv(Date.prototype, "getTimezoneOffset", function () { return offsetAt(this.getTime()); });
    defv(origDTF.prototype, "resolvedOptions", function () {
      var o = origResolved.call(this);
      if (o && (!o.timeZone || o.timeZone === realTz)) o.timeZone = TZ;
      return o;
    });
  } catch (e) {}

  try {
    function patchGL(ctx) {
      var orig = ctx.getParameter;
      ctx.getParameter = function (p) {
        if (p === 37445 || p === 7936) return GPU_V;
        if (p === 37446 || p === 7937) return GPU_R;
        return orig.apply(this, arguments);
      };
    }
    patchGL(WebGLRenderingContext.prototype);
    if (window.WebGL2RenderingContext) patchGL(WebGL2RenderingContext.prototype);
  } catch (e) {}

  try {
    var origToDataURL = HTMLCanvasElement.prototype.toDataURL;
    var origGID = CanvasRenderingContext2D.prototype.getImageData;
    var noised = new WeakSet();
    function noiseCanvas(canvas) {
      try {
        if (noised.has(canvas) || canvas.isConnected || canvas.width * canvas.height > 262144) return;
        var ctx = canvas.getContext("2d");
        if (!ctx) return;
        var w = Math.min(canvas.width, 64), h = Math.min(canvas.height, 64);
        if (w < 1 || h < 1) return;
        var img = origGID.call(ctx, 0, 0, w, h);
        for (var i = 0; i < 6; i++) {
          var idx = Math.floor(rnd() * (w * h)) * 4;
          img.data[idx] = (img.data[idx] + (rnd() > 0.5 ? 1 : 255)) & 255;
          img.data[idx + 1] = (img.data[idx + 1] + (rnd() > 0.5 ? 1 : 255)) & 255;
        }
        ctx.putImageData(img, 0, 0);
        noised.add(canvas);
      } catch (e) {}
    }
    defv(HTMLCanvasElement.prototype, "toDataURL", function () {
      noiseCanvas(this);
      return origToDataURL.apply(this, arguments);
    });
  } catch (e) {}

  try {
    if (window.AnalyserNode) {
      var origFloat = AnalyserNode.prototype.getFloatFrequencyData;
      defv(AnalyserNode.prototype, "getFloatFrequencyData", function (arr) {
        origFloat.call(this, arr);
        for (var i = 0; i < Math.min(arr.length, 8); i++) arr[i] += (rnd() - 0.5) * 0.02;
      });
    }
  } catch (e) {}

  try { def(N, "connection", { effectiveType: "4g", rtt: 50 + Math.round(rnd() * 100), downlink: 5 + rnd() * 10, saveData: false }); } catch (e) {}
  try { def(N, "getBattery", function () { return Promise.resolve({ charging: true, level: 0.5 + rnd() * 0.5 }); }); } catch (e) {}
  try { window.RTCPeerConnection = undefined; window.webkitRTCPeerConnection = undefined; } catch (e) {}
})();
