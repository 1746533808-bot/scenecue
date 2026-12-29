/**
 * SceneCue 3D — Multi-Scene Input (RGB + Pose) -> Output (3DGS / Point Cloud Free-Roam) Studio
 *
 * Features:
 * - Multi-scene switching (`GET /api/scenes`, `GET /api/overview?scene_id=...`)
 * - True WebGL2 3D Gaussian Splatting renderer (`SCGS` v1 binary + GPU DataTextures +
 *   16-bit counting back-to-front depth sort + exact EWA 2D covariance elliptical alpha blending)
 * - Fast binary point cloud fallback (`SC3D` v1) for point-cloud methods & GT reference
 * - Left: Active RGB preview, human-readable 6DoF pose (XYZ + Yaw/Pitch/Roll), thumbnail gallery
 * - Right: Free-roam 3D viewport (mouse Orbit/Pan/Zoom + auto-scaled WASD/Arrow/QE),
 *   numbered camera frustums, 3D camera trajectory polyline, textured mini photo plane inside
 *   selected frustum, GT-Error heatmap on BOTH 3DGS & point clouds, Synced Split View vs GT,
 *   and 「📸 当前机位模拟拍摄（供 LLM 选点）」live GPU viewfinder preview!
 * - Graceful outdoor scene handling (`has_dense_gt_depth: false` / sparse GT)
 */

import * as THREE from 'three';
import { OrbitControls } from '/vendor/OrbitControls.js';

// ---------------------------------------------------------------------------
// Method Display Labels & Ordering
// ---------------------------------------------------------------------------

const METHOD_SHORT_LABELS = {
  brush_cleaned: '✨ 净化版 · Brush去黑絮',
  difix3d_wide_topdown: '✨ 俯视增强 · Difix3D+大视角',
  tsdf_textured_mesh: '🧱 水密纹理网格 · TSDF',
  openmvs_mesh: '🏭 工业纹理网格 · OpenMVS',
  brush_3dgs: '🏭 工业引擎 · Brush 3DGS',
  lichtfeld_3dgs: '🏭 工业引擎 · LichtFeld 3DGS',
  difix3d_distilled: '✨ 工业级 · Difix3D+蒸馏3DGS',
  difix3d_post: '✨ 工业级 · Difix3D+精修',
  clean_3dgs_mcmc: '✨ 抗漂浮 · MCMC 3DGS',
  clean_3dgs_sh2_exposure: '✨ 洁净墙面 · 曝光+SH2 3DGS',
  clean_3dgs_geo: '✨ 抗漂浮 · 几何正则 3DGS',
  clean_2dgs: '✨ 洁净表面 · 2DGS 面元',
  fast_3dgs: '基线 · 原始3DGS',
  hybrid_mvs_da2_fusion: '点云 · 多视图MVS融合',
  depth_anything_v2_aligned: '点云 · Depth Anything V2',
  gpu_planesweep_mvs: '点云 · GPU平面扫描MVS',
  arcore_sim_depth: '对照 · ARCore模拟',
  gt_rgbd: '参考 · 真实3D(GT)',
};

const METHOD_ORDER = [
  'brush_cleaned',
  'difix3d_wide_topdown',
  'tsdf_textured_mesh',
  'openmvs_mesh',
  'brush_3dgs',
  'lichtfeld_3dgs',
  'difix3d_distilled',
  'difix3d_post',
  'clean_3dgs_mcmc',
  'clean_3dgs_sh2_exposure',
  'clean_3dgs_geo',
  'clean_2dgs',
  'fast_3dgs',
  'hybrid_mvs_da2_fusion',
  'depth_anything_v2_aligned',
  'gpu_planesweep_mvs',
  'arcore_sim_depth',
  'gt_rgbd',
];

const PROD_ENGINE_IDS = new Set(['brush_3dgs', 'brush_cleaned', 'lichtfeld_3dgs', 'openmvs_mesh', 'tsdf_textured_mesh']);

// ---------------------------------------------------------------------------
// Application State
// ---------------------------------------------------------------------------

const state = {
  scenes: [],
  activeSceneId: null,
  overview: null,
  methods: [],
  methodMap: new Map(),
  activeMethodId: null,

  activeSplit: 'input', // 'input' | 'eval'
  activeFrameIndex: 0,
  selectedEvalFrameId: null,

  // 3D Viewer settings
  colorMode: 'rgb', // 'rgb' | 'error'
  splitView: false,
  showPoses: true,
  showMeshUnderlay: false,
  thresholdCm: 5.0,
  heatmapMaxCm: 10.0,
  pointSize: 3.2,

  // Caches & requests
  pointCloudCache: new Map(), // `${sceneId}:${methodId}` -> SC3D
  splatsCache: new Map(),     // `${sceneId}:${methodId}` -> SCGS
  meshCache: new Map(),       // `${sceneId}:${methodId}` -> { parsed, texture }
  liveEvalAbort: null,
  liveEvalTimer: null,

  // Viewfinder capture state
  vfData: null,
  vfShowMask: false,
  vfEnhanceDifix: false,
};

// ---------------------------------------------------------------------------
// GLSL Shaders: (A) Point Cloud  (B) True WebGL2 3D Gaussian Splatting
// ---------------------------------------------------------------------------

const TURBO_GLSL = /* glsl */ `
  vec3 turboColormap(float t) {
    t = clamp(t, 0.0, 1.0);
    vec3 c0 = vec3(0.11, 0.23, 0.58);
    vec3 c1 = vec3(0.02, 0.71, 0.83);
    vec3 c2 = vec3(0.13, 0.78, 0.37);
    vec3 c3 = vec3(0.98, 0.80, 0.09);
    vec3 c4 = vec3(0.94, 0.26, 0.26);
    if (t < 0.25) return mix(c0, c1, t / 0.25);
    if (t < 0.50) return mix(c1, c2, (t - 0.25) / 0.25);
    if (t < 0.75) return mix(c2, c3, (t - 0.50) / 0.25);
    return mix(c3, c4, (t - 0.75) / 0.25);
  }
`;

const POINT_VS = /* glsl */ `
  attribute float aError;
  uniform float uPointSize;
  uniform float uPixelRatio;
  uniform float uHeatmapMaxM;
  uniform int uColorMode;
  varying vec3 vColor;
  ${TURBO_GLSL}
  void main() {
    vColor = (uColorMode == 1) ? turboColormap(aError / max(uHeatmapMaxM, 0.005)) : color;
    vec4 mvPos = modelViewMatrix * vec4(position, 1.0);
    gl_Position = projectionMatrix * mvPos;
    float dist = max(-mvPos.z, 0.35);
    gl_PointSize = uPointSize * uPixelRatio * clamp(2.4 / dist, 0.6, 2.4);
  }
`;

const POINT_FS = /* glsl */ `
  varying vec3 vColor;
  void main() {
    vec2 p = gl_PointCoord - vec2(0.5);
    float r2 = dot(p, p);
    if (r2 > 0.25) discard;
    gl_FragColor = vec4(vColor, smoothstep(0.25, 0.16, r2));
  }
`;

// Real Textured / Vertex-Colored Triangle Mesh Shader (with GT-Error Heatmap & Hybrid Underlay Depth Bias)
const MESH_VS = /* glsl */ `
  attribute float aError;
  uniform float uDepthBiasM;
  varying vec2 vUv;
  varying vec3 vColor;
  varying float vError;

  void main() {
    vUv = uv;
    vColor = color;
    vError = aError;
    vec4 mvPos = modelViewMatrix * vec4(position, 1.0);
    // In Hybrid Underlay mode, push mesh 2.5cm further along -Z so foreground 3DGS splats never Z-fight
    mvPos.z -= uDepthBiasM;
    gl_Position = projectionMatrix * mvPos;
  }
`;

const MESH_FS = /* glsl */ `
  uniform sampler2D uMap;
  uniform int uHasMap;
  uniform int uColorMode;
  uniform float uHeatmapMaxM;

  varying vec2 vUv;
  varying vec3 vColor;
  varying float vError;

  ${TURBO_GLSL}

  void main() {
    vec3 col;
    if (uColorMode == 1) {
      col = turboColormap(vError / max(uHeatmapMaxM, 0.005));
    } else if (uHasMap == 1) {
      col = texture2D(uMap, vUv).rgb;
    } else {
      col = vColor;
    }
    gl_FragColor = vec4(col, 1.0);
  }
`;

const SPLAT_VS = /* glsl */ `
  attribute float aSplatIndex;

  uniform sampler2D uTexCenterErr;
  uniform sampler2D uTexScale;
  uniform sampler2D uTexQuat;
  uniform sampler2D uTexColor;
  uniform sampler2D uTexSh;
  uniform float uTexW;
  uniform float uTexH;
  uniform float uShTexW;
  uniform float uShTexH;
  uniform float uShScale;
  uniform int uHasSh;
  uniform vec3 uCamWorldPos;
  uniform vec2 uViewport;
  uniform float uHeatmapMaxM;
  uniform int uColorMode;

  varying vec3 vColor;
  varying float vAlpha;
  varying vec2 vQuadPos;

  ${TURBO_GLSL}

  vec4 fetchShTexel(float linearIdx) {
    float r = floor((linearIdx + 0.25) / uShTexW);
    float c = linearIdx - r * uShTexW;
    vec4 raw = texture2D(uTexSh, vec2((c + 0.5) / uShTexW, (r + 0.5) / uShTexH));
    return (raw * 255.0 - 128.0) * (uShScale / 127.0);
  }

  vec3 evalSh2(vec3 dc, vec3 center, float splatIdx) {
    vec3 dir = normalize(center - uCamWorldPos);
    float x = dir.x, y = dir.y, z = dir.z;
    float base = splatIdx * 6.0;
    vec4 t0 = fetchShTexel(base + 0.0);
    vec4 t1 = fetchShTexel(base + 1.0);
    vec4 t2 = fetchShTexel(base + 2.0);
    vec4 t3 = fetchShTexel(base + 3.0);
    vec4 t4 = fetchShTexel(base + 4.0);
    vec4 t5 = fetchShTexel(base + 5.0);

    vec3 b0 = t0.rgb;
    vec3 b1 = vec3(t0.a, t1.rg);
    vec3 b2 = vec3(t1.ba, t2.r);
    vec3 b3 = t2.gba;
    vec3 b4 = t3.rgb;
    vec3 b5 = vec3(t3.a, t4.rg);
    vec3 b6 = vec3(t4.ba, t5.r);
    vec3 b7 = t5.gba;

    vec3 res = dc + 0.48860251 * (-y * b0 + z * b1 - x * b2);
    float xx = x * x, yy = y * y, zz = z * z;
    res += (
      1.09254843 * (x * y) * b3
      - 1.09254843 * (y * z) * b4
      + 0.31539157 * (2.0 * zz - xx - yy) * b5
      - 1.09254843 * (x * z) * b6
      + 0.54627422 * (xx - yy) * b7
    );
    return clamp(res, 0.0, 1.0);
  }

  mat3 quatToMat3(vec4 q) {
    // q = (w, x, y, z)
    float w = q.x, x = q.y, y = q.z, z = q.w;
    return mat3(
      1.0 - 2.0 * (y * y + z * z), 2.0 * (x * y + w * z),       2.0 * (x * z - w * y),
      2.0 * (x * y - w * z),       1.0 - 2.0 * (x * x + z * z), 2.0 * (y * z + w * x),
      2.0 * (x * z + w * y),       2.0 * (y * z - w * x),       1.0 - 2.0 * (x * x + y * y)
    );
  }

  void main() {
    float row = floor((aSplatIndex + 0.25) / uTexW);
    float col = aSplatIndex - row * uTexW;
    vec2 texUv = vec2((col + 0.5) / uTexW, (row + 0.5) / uTexH);

    vec4 centerErr = texture2D(uTexCenterErr, texUv);
    vec3 center = centerErr.xyz;
    float gtErr = centerErr.w;

    vec4 camPos = modelViewMatrix * vec4(center, 1.0);
    float tz = -camPos.z;
    if (tz < 0.08) {
      gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
      vAlpha = 0.0;
      vQuadPos = vec2(10.0);
      return;
    }

    vec4 clipCenter = projectionMatrix * camPos;
    vec3 ndcCenter = clipCenter.xyz / clipCenter.w;
    if (abs(ndcCenter.x) > 1.35 || abs(ndcCenter.y) > 1.35 || ndcCenter.z < -1.0 || ndcCenter.z > 1.0) {
      gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
      vAlpha = 0.0;
      vQuadPos = vec2(10.0);
      return;
    }

    vec4 colAlpha = texture2D(uTexColor, texUv);
    // Smooth near-camera lens fade prevents 5cm-away splats from becoming giant smudges while roaming
    float nearFade = smoothstep(0.08, 0.22, tz);
    float effAlpha = colAlpha.a * nearFade;
    if (effAlpha < 0.015) {
      gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
      vAlpha = 0.0;
      vQuadPos = vec2(10.0);
      return;
    }

    vec3 scale = texture2D(uTexScale, texUv).xyz;
    vec4 quat = texture2D(uTexQuat, texUv);

    // 3D covariance factor in camera space: T = V * R * diag(s)
    mat3 R = quatToMat3(quat);
    mat3 M = mat3(R[0] * scale.x, R[1] * scale.y, R[2] * scale.z);
    mat3 T = mat3(modelViewMatrix) * M;

    // Focal lengths in logical pixels (matching EWA low-pass 0.3 px^2 from trainer)
    float fx = projectionMatrix[0][0] * 0.5 * uViewport.x;
    float fy = projectionMatrix[1][1] * 0.5 * uViewport.y;

    float limX = 1.3 * (0.5 * uViewport.x / max(fx, 1.0));
    float limY = 1.3 * (0.5 * uViewport.y / max(fy, 1.0));
    float tx = clamp(camPos.x / tz, -limX, limX) * tz;
    float ty = clamp(camPos.y / tz, -limY, limY) * tz;

    // EWA projection Jacobian rows (Three.js view space looks down -Z => tz = -z)
    float invTz = 1.0 / tz;
    float invTz2 = invTz * invTz;
    vec3 j0 = vec3(fx * invTz, 0.0, fx * tx * invTz2);
    vec3 j1 = vec3(0.0, fy * invTz, fy * ty * invTz2);

    vec3 jt0 = vec3(dot(j0, T[0]), dot(j0, T[1]), dot(j0, T[2]));
    vec3 jt1 = vec3(dot(j1, T[0]), dot(j1, T[1]), dot(j1, T[2]));

    float raw00 = dot(jt0, jt0);
    float cov01 = dot(jt0, jt1);
    float raw11 = dot(jt1, jt1);

    float cov00 = raw00 + 0.3;
    float cov11 = raw11 + 0.3;

    float detRaw = max(1e-6, raw00 * raw11 - cov01 * cov01);
    float det = max(0.05, cov00 * cov11 - cov01 * cov01);
    // Mip-Splatting 2D opacity compensation prevents distant sub-pixel splats from darkening/speckling
    float mipComp = sqrt(clamp(detRaw / det, 0.04, 1.0));

    float mid = 0.5 * (cov00 + cov11);
    float disc = sqrt(max(0.0, mid * mid - det));
    float l1 = mid + disc;
    float l2 = max(0.05, mid - disc);

    vec2 v1;
    if (abs(cov01) > 1e-5) {
      v1 = normalize(vec2(cov01, l1 - cov00));
    } else {
      v1 = (cov00 >= cov11) ? vec2(1.0, 0.0) : vec2(0.0, 1.0);
    }
    vec2 v2 = vec2(-v1.y, v1.x);

    float r1 = min(3.0 * sqrt(l1), 512.0);
    float r2 = min(3.0 * sqrt(l2), 512.0);

    vec2 quad = position.xy;
    vec2 pxOff = v1 * (quad.x * r1) + v2 * (quad.y * r2);
    vec2 ndcOff = (pxOff * 2.0) / max(uViewport, vec2(1.0));

    gl_Position = vec4(ndcCenter.xy + ndcOff, ndcCenter.z, 1.0);
    vQuadPos = quad * 3.0;
    vAlpha = effAlpha * mipComp;
    if (uColorMode == 1) {
      vColor = turboColormap(gtErr / max(uHeatmapMaxM, 0.005));
    } else if (uHasSh == 1) {
      vColor = evalSh2(colAlpha.rgb, center, aSplatIndex);
    } else {
      vColor = colAlpha.rgb;
    }
  }
`;

const SPLAT_FS = /* glsl */ `
  varying vec3 vColor;
  varying float vAlpha;
  varying vec2 vQuadPos;

  void main() {
    float r2 = dot(vQuadPos, vQuadPos);
    if (r2 > 9.0) discard;
    float alpha = min(0.99, vAlpha * exp(-0.5 * r2));
    if (alpha < 1.0 / 255.0) discard;
    // Premultiplied alpha output (paired with ONE, ONE_MINUS_SRC_ALPHA) eliminates dark fringes
    gl_FragColor = vec4(vColor * alpha, alpha);
  }
`;

// ---------------------------------------------------------------------------
// Fast GPU-DataTexture 3DGS Mesh with Zero-Alloc 16-bit Counting Depth Sort
// ---------------------------------------------------------------------------

class GaussianSplatLayer {
  constructor(parsed) {
    this.numSplats = parsed.numSplats;
    this.means = parsed.means; // Float32Array(N*3)

    const texW = 2048;
    const texH = Math.max(1, Math.ceil(this.numSplats / texW));
    const totalTexels = texW * texH;

    const centerErrArr = new Float32Array(totalTexels * 4);
    const scaleArr = new Float32Array(totalTexels * 4);
    const quatArr = new Float32Array(totalTexels * 4);
    const colorArr = new Uint8Array(totalTexels * 4);

    const { means, scales, quats, rgba, gtErrorM } = parsed;
    for (let i = 0; i < this.numSplats; i++) {
      const i3 = i * 3;
      const i4 = i * 4;
      centerErrArr[i4] = means[i3];
      centerErrArr[i4 + 1] = means[i3 + 1];
      centerErrArr[i4 + 2] = means[i3 + 2];
      centerErrArr[i4 + 3] = gtErrorM[i];

      scaleArr[i4] = scales[i3];
      scaleArr[i4 + 1] = scales[i3 + 1];
      scaleArr[i4 + 2] = scales[i3 + 2];

      quatArr[i4] = quats[i4];
      quatArr[i4 + 1] = quats[i4 + 1];
      quatArr[i4 + 2] = quats[i4 + 2];
      quatArr[i4 + 3] = quats[i4 + 3];

      colorArr[i4] = rgba[i4];
      colorArr[i4 + 1] = rgba[i4 + 1];
      colorArr[i4 + 2] = rgba[i4 + 2];
      colorArr[i4 + 3] = rgba[i4 + 3];
    }

    const makeFloatTex = (arr) => {
      const t = new THREE.DataTexture(arr, texW, texH, THREE.RGBAFormat, THREE.FloatType);
      t.minFilter = THREE.NearestFilter;
      t.magFilter = THREE.NearestFilter;
      t.generateMipmaps = false;
      t.flipY = false;
      t.needsUpdate = true;
      return t;
    };

    this.texCenterErr = makeFloatTex(centerErrArr);
    this.texScale = makeFloatTex(scaleArr);
    this.texQuat = makeFloatTex(quatArr);
    this.texColor = new THREE.DataTexture(colorArr, texW, texH, THREE.RGBAFormat, THREE.UnsignedByteType);
    this.texColor.minFilter = THREE.NearestFilter;
    this.texColor.magFilter = THREE.NearestFilter;
    this.texColor.generateMipmaps = false;
    this.texColor.flipY = false;
    this.texColor.colorSpace = THREE.NoColorSpace;
    this.texColor.needsUpdate = true;

    // Optional SH Degree 1/2 texture (6 RGBA8 texels per splat = 8 RGB bands)
    this.hasSh = Boolean(parsed.shU8 && parsed.shScale > 0);
    const shTexW = 2048;
    const shTexH = this.hasSh ? Math.max(1, Math.ceil((this.numSplats * 6) / shTexW)) : 1;
    const shBuf = new Uint8Array(shTexW * shTexH * 4);
    shBuf.fill(128);
    if (this.hasSh) {
      shBuf.set(parsed.shU8.subarray(0, Math.min(parsed.shU8.length, shBuf.length)));
    }
    this.texSh = new THREE.DataTexture(shBuf, shTexW, shTexH, THREE.RGBAFormat, THREE.UnsignedByteType);
    this.texSh.minFilter = THREE.NearestFilter;
    this.texSh.magFilter = THREE.NearestFilter;
    this.texSh.generateMipmaps = false;
    this.texSh.flipY = false;
    this.texSh.colorSpace = THREE.NoColorSpace;
    this.texSh.needsUpdate = true;

    // Instanced unit quad [-1, 1]^2
    const geom = new THREE.InstancedBufferGeometry();
    geom.setAttribute('position', new THREE.BufferAttribute(new Float32Array([
      -1, -1, 0,
       1, -1, 0,
       1,  1, 0,
      -1,  1, 0,
    ]), 3));
    geom.setIndex([0, 1, 2, 0, 2, 3]);

    this.sortedIndices = new Float32Array(this.numSplats);
    for (let i = 0; i < this.numSplats; i++) this.sortedIndices[i] = i;
    this.indexAttr = new THREE.InstancedBufferAttribute(this.sortedIndices, 1);
    this.indexAttr.setUsage(THREE.DynamicDrawUsage);
    geom.setAttribute('aSplatIndex', this.indexAttr);
    geom.instanceCount = this.numSplats;

    const mat = new THREE.ShaderMaterial({
      vertexShader: SPLAT_VS,
      fragmentShader: SPLAT_FS,
      transparent: true,
      depthTest: true,
      depthWrite: false,
      blending: THREE.CustomBlending,
      blendEquation: THREE.AddEquation,
      blendSrc: THREE.OneFactor,
      blendDst: THREE.OneMinusSrcAlphaFactor,
      blendSrcAlpha: THREE.OneFactor,
      blendDstAlpha: THREE.OneMinusSrcAlphaFactor,
      uniforms: {
        uTexCenterErr: { value: this.texCenterErr },
        uTexScale: { value: this.texScale },
        uTexQuat: { value: this.texQuat },
        uTexColor: { value: this.texColor },
        uTexSh: { value: this.texSh },
        uTexW: { value: texW },
        uTexH: { value: texH },
        uShTexW: { value: shTexW },
        uShTexH: { value: shTexH },
        uShScale: { value: this.hasSh ? parsed.shScale : 0.0 },
        uHasSh: { value: this.hasSh ? 1 : 0 },
        uCamWorldPos: { value: new THREE.Vector3() },
        uViewport: { value: new THREE.Vector2(800, 600) },
        uHeatmapMaxM: { value: state.heatmapMaxCm / 100.0 },
        uColorMode: { value: state.colorMode === 'error' ? 1 : 0 },
      },
    });

    this.mesh = new THREE.Mesh(geom, mat);
    this.mesh.frustumCulled = false;
    this.mesh.renderOrder = 1;

    // Pre-allocated sort buffers (zero GC!)
    this._buckets = 65536;
    this._counts = new Uint32Array(this._buckets);
    this._depths = new Float32Array(this.numSplats);
    this._visIds = new Uint32Array(this.numSplats);
    this._mvMat = new THREE.Matrix4();
    this._lastDir = new THREE.Vector3(0, 0, 0);
    this._lastPos = new THREE.Vector3(Infinity, Infinity, Infinity);
    this._forceSort = true;
  }

  sortIfNeeded(camera, rootObject) {
    const camPos = camera.position;
    const camDir = new THREE.Vector3();
    camera.getWorldDirection(camDir);

    if (
      !this._forceSort
      && camDir.dot(this._lastDir) > 0.9994
      && camPos.distanceToSquared(this._lastPos) < 0.0004
    ) {
      return;
    }
    this._forceSort = false;
    this._lastDir.copy(camDir);
    this._lastPos.copy(camPos);

    camera.updateMatrixWorld();
    rootObject.updateMatrixWorld();
    this._mvMat.multiplyMatrices(camera.matrixWorldInverse, rootObject.matrixWorld);
    const e = this._mvMat.elements;
    const m2 = e[2], m6 = e[6], m10 = e[10], m14 = e[14];

    const n = this.numSplats;
    const means = this.means;
    const depths = this._depths;
    const visIds = this._visIds;
    let visCount = 0;
    let minZ = Infinity;
    let maxZ = -Infinity;

    for (let i = 0; i < n; i++) {
      const i3 = i * 3;
      const zCam = m2 * means[i3] + m6 * means[i3 + 1] + m10 * means[i3 + 2] + m14;
      if (zCam >= -0.08) continue; // behind camera or too close to lens
      depths[visCount] = zCam;
      visIds[visCount] = i;
      if (zCam < minZ) minZ = zCam;
      if (zCam > maxZ) maxZ = zCam;
      visCount++;
    }

    if (visCount === 0) {
      this.mesh.geometry.instanceCount = 0;
      return;
    }

    const counts = this._counts;
    counts.fill(0);
    const maxBucket = this._buckets - 1;
    const span = maxZ - minZ;
    const invSpan = span > 1e-6 ? maxBucket / span : 0.0;

    // Ascending zCam => most negative (furthest) first, closest last = back-to-front!
    for (let k = 0; k < visCount; k++) {
      const b = ((depths[k] - minZ) * invSpan) | 0;
      counts[b < 0 ? 0 : (b > maxBucket ? maxBucket : b)]++;
    }

    let sum = 0;
    for (let b = 0; b < this._buckets; b++) {
      const c = counts[b];
      counts[b] = sum;
      sum += c;
    }

    const out = this.sortedIndices;
    for (let k = 0; k < visCount; k++) {
      const b0 = ((depths[k] - minZ) * invSpan) | 0;
      const b = b0 < 0 ? 0 : (b0 > maxBucket ? maxBucket : b0);
      out[counts[b]++] = visIds[k];
    }

    this.mesh.geometry.instanceCount = visCount;
    this.indexAttr.needsUpdate = true;
  }

  dispose() {
    this.mesh.geometry.dispose();
    this.mesh.material.dispose();
    this.texCenterErr.dispose();
    this.texScale.dispose();
    this.texQuat.dispose();
    this.texColor.dispose();
    this.texSh.dispose();
  }
}

// ---------------------------------------------------------------------------
// Three.js Free-Roam 3D Viewport (3DGS + Point Clouds + Poses + Trajectory)
// ---------------------------------------------------------------------------

class SpatialViewport {
  constructor(canvas, container) {
    this.canvas = canvas;
    this.container = container;

    this.renderer = new THREE.WebGLRenderer({
      canvas,
      antialias: true,
      alpha: false,
      powerPreference: 'high-performance',
      preserveDrawingBuffer: true,
    });
    this.renderer.setClearColor(0x0b101b, 1.0);
    this.renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, 2));

    this.sceneMain = new THREE.Scene();
    this.rootMain = new THREE.Group();
    this.sceneMain.add(this.rootMain);

    this.sceneGt = new THREE.Scene();
    this.rootGt = new THREE.Group();
    this.sceneGt.add(this.rootGt);

    this.camera = new THREE.PerspectiveCamera(54, 1.6, 0.04, 250);
    this.camera.position.set(2.0, 1.2, 2.0);

    this.controls = new OrbitControls(this.camera, canvas);
    this.controls.enableDamping = true;
    this.controls.dampingFactor = 0.08;
    this.controls.rotateSpeed = 0.78;
    this.controls.panSpeed = 0.75;
    this.controls.zoomSpeed = 1.0;
    this.controls.minDistance = 0.12;
    this.controls.maxDistance = 120.0;

    this.gridMain = new THREE.GridHelper(10, 20, 0x2a3b58, 0x172133);
    this.gridGt = new THREE.GridHelper(10, 20, 0x3b3524, 0x1d202b);
    this.sceneMain.add(this.gridMain);
    this.sceneGt.add(this.gridGt);

    // Active 3D content (GaussianSplatLayer OR Triangle Mesh OR Points) + optional Hybrid Mesh Underlay
    this.splatLayer = null;
    this.methodMesh = null;
    this.methodPoints = null;
    this.underlayMesh = null;
    this.gtPoints = null;

    // 1x1 neutral fallback texture for vertex-colored meshes
    const dummyTex = new THREE.DataTexture(new Uint8Array([255, 255, 255, 255]), 1, 1, THREE.RGBAFormat);
    dummyTex.needsUpdate = true;
    this._dummyWhiteTex = dummyTex;

    // Poses + Trajectory + Selected Textured Photo Plane
    this.posesMain = new THREE.Group();
    this.posesGt = new THREE.Group();
    this.posesMain.renderOrder = 2;
    this.posesGt.renderOrder = 2;
    this.rootMain.add(this.posesMain);
    this.rootGt.add(this.posesGt);

    this.selectedPhotoMesh = null;
    this.textureLoader = new THREE.TextureLoader();
    this.textureCache = new Map();

    this.pickTargets = [];
    this.frustumEntries = [];
    this.hoveredEntry = null;

    this.sceneCenter = new THREE.Vector3();
    this.sceneRadius = 1.8;
    this.frustumDepthInput = 0.21;
    this.frustumDepthEval = 0.25;
    this.defaultCamPos = new THREE.Vector3(2, 1.2, 2);
    this.defaultTarget = new THREE.Vector3();
    this.defaultFov = 54;

    this.flyAnim = null;
    this.keys = new Set();
    this._lastTime = performance.now();
    this._lastHudTime = 0;

    this.raycaster = new THREE.Raycaster();
    this.pointerNdc = new THREE.Vector2();
    this.pointerDown = { x: 0, y: 0 };

    this._bindEvents();
    this.resize();
    this._animate();
  }

  _bindEvents() {
    new ResizeObserver(() => this.resize()).observe(this.container);

    this.canvas.addEventListener('pointerdown', (e) => {
      this.pointerDown = { x: e.clientX, y: e.clientY };
      this.flyAnim = null;
    });

    this.canvas.addEventListener('pointermove', (e) => {
      if (!state.showPoses || this.pickTargets.length === 0) return;
      const hit = this._pickFrustum(e);
      this._setHovered(hit, e);
    });

    this.canvas.addEventListener('pointerup', (e) => {
      if (Math.hypot(e.clientX - this.pointerDown.x, e.clientY - this.pointerDown.y) > 5) return;
      if (!state.showPoses) return;
      const hit = this._pickFrustum(e);
      if (hit) onFrustumClickedIn3D(hit.split, hit.frame.index);
    });

    this.canvas.addEventListener('pointerleave', () => this._setHovered(null, null));

    window.addEventListener('keydown', (e) => {
      const tag = document.activeElement?.tagName;
      if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return;
      if (!document.getElementById('modal-photo').hidden || !document.getElementById('modal-table').hidden) {
        if (e.key === 'Escape') closeAllModals();
        return;
      }
      const k = e.key.toLowerCase();
      if (['w', 'a', 's', 'd', 'q', 'e', 'arrowup', 'arrowdown', 'arrowleft', 'arrowright', 'shift'].includes(k)) {
        this.keys.add(k);
        this.flyAnim = null;
      }
    });
    window.addEventListener('keyup', (e) => this.keys.delete(e.key.toLowerCase()));
    window.addEventListener('blur', () => this.keys.clear());
  }

  _stepKeyboardMove(dtSec) {
    if (this.keys.size === 0) return;
    // Auto-scale free-roam walk speed to scene size (tabletop ~1.4m/s, room ~2.5m/s, outdoor ~8m/s)
    const baseSpeed = THREE.MathUtils.clamp(this.sceneRadius * 0.65, 1.35, 12.0);
    const speed = (this.keys.has('shift') ? baseSpeed * 2.4 : baseSpeed) * dtSec;

    const forward = new THREE.Vector3();
    this.camera.getWorldDirection(forward);
    forward.normalize();
    const right = new THREE.Vector3().crossVectors(forward, this.camera.up).normalize();
    const up = this.camera.up.clone().normalize();

    const delta = new THREE.Vector3();
    if (this.keys.has('w') || this.keys.has('arrowup')) delta.addScaledVector(forward, speed);
    if (this.keys.has('s') || this.keys.has('arrowdown')) delta.addScaledVector(forward, -speed);
    if (this.keys.has('d') || this.keys.has('arrowright')) delta.addScaledVector(right, speed);
    if (this.keys.has('a') || this.keys.has('arrowleft')) delta.addScaledVector(right, -speed);
    if (this.keys.has('e')) delta.addScaledVector(up, speed);
    if (this.keys.has('q')) delta.addScaledVector(up, -speed);

    if (delta.lengthSq() > 0) {
      this.camera.position.add(delta);
      this.controls.target.add(delta);
    }
  }

  getCurrentPoseWc() {
    this.camera.updateMatrixWorld(true);
    this.rootMain.updateMatrixWorld(true);
    const invRoot = this.rootMain.matrixWorld.clone().invert();
    const mThreeInDataset = invRoot.multiply(this.camera.matrixWorld);
    // Three.js cam (+X right, +Y up, -Z forward) -> OpenCV cam (+X right, +Y down, +Z forward)
    const cvFlip = new THREE.Matrix4().makeScale(1, -1, -1);
    const mCv = mThreeInDataset.multiply(cvFlip);
    const e = mCv.elements;
    return [
      [e[0], e[4], e[8], e[12]],
      [e[1], e[5], e[9], e[13]],
      [e[2], e[6], e[10], e[14]],
      [e[3], e[7], e[11], e[15]],
    ];
  }

  _pickFrustum(event) {
    const rect = this.canvas.getBoundingClientRect();
    let relX = event.clientX - rect.left;
    let width = rect.width;
    if (state.splitView) {
      width = rect.width * 0.5;
      if (relX > width) relX -= width;
    }
    const relY = event.clientY - rect.top;
    this.pointerNdc.x = (relX / width) * 2 - 1;
    this.pointerNdc.y = -(relY / rect.height) * 2 + 1;
    this.raycaster.setFromCamera(this.pointerNdc, this.camera);
    const hits = this.raycaster.intersectObjects(this.pickTargets, false);
    return hits.length > 0 ? hits[0].object.userData.entry : null;
  }

  _setHovered(entry, event) {
    const tip = document.getElementById('frustum-tooltip');
    if (this.hoveredEntry && this.hoveredEntry !== entry) {
      this._styleEntry(this.hoveredEntry, false);
    }
    this.hoveredEntry = entry;
    if (!entry) {
      tip.hidden = true;
      this.canvas.style.cursor = 'grab';
      return;
    }
    this._styleEntry(entry, true);
    this.canvas.style.cursor = 'pointer';
    const rect = this.canvas.getBoundingClientRect();
    const label = entry.split === 'eval'
      ? `留出验真位姿 #${entry.frame.index + 1} · 点击选中并定位`
      : `输入位姿 #${String(entry.frame.index + 1).padStart(2, '0')} · 点击选中并定位`;
    tip.textContent = label;
    tip.style.left = `${event.clientX - rect.left}px`;
    tip.style.top = `${event.clientY - rect.top}px`;
    tip.hidden = false;
  }

  _styleEntry(entry, hovered) {
    const selected = entry.split === state.activeSplit && entry.frame.index === state.activeFrameIndex;
    const baseColor = entry.split === 'eval' ? 0xf59e0b : 0x22d3ee;
    const color = selected || hovered ? 0xffffff : baseColor;
    const opacity = selected ? 1.0 : (hovered ? 0.96 : (entry.split === 'eval' ? 0.85 : 0.55));
    entry.linesMain.material.color.setHex(color);
    entry.linesMain.material.opacity = opacity;
    entry.linesGt.material.color.setHex(color);
    entry.linesGt.material.opacity = opacity;
  }

  refreshSelectionVisuals(activeFrame, split) {
    for (const entry of this.frustumEntries) {
      this._styleEntry(entry, entry === this.hoveredEntry);
    }
    this._updateSelectedPhotoPlane(activeFrame, split);
  }

  _updateSelectedPhotoPlane(frame, split) {
    if (this.selectedPhotoMesh) {
      this.posesMain.remove(this.selectedPhotoMesh);
      this.selectedPhotoMesh.geometry.dispose();
      this.selectedPhotoMesh.material.dispose();
      this.selectedPhotoMesh = null;
    }
    if (!frame || !frame.pose_wc || !frame.rgb_url) return;

    const intr = state.overview?.meta?.intrinsics;
    const fx = intr?.fx || 530;
    const fy = intr?.fy || 527;
    const cx = intr?.cx || 320;
    const cy = intr?.cy || 240;
    const w = intr?.width || 640;
    const h = intr?.height || 480;

    const depth = split === 'eval' ? this.frustumDepthEval : this.frustumDepthInput;
    const x0 = ((0 - cx) / fx) * depth;
    const x1 = ((w - cx) / fx) * depth;
    const y0 = ((0 - cy) / fy) * depth;
    const y1 = ((h - cy) / fy) * depth;

    const m = frame.pose_wc;
    const xform = (x, y, z) => new THREE.Vector3(
      m[0][0] * x + m[0][1] * y + m[0][2] * z + m[0][3],
      m[1][0] * x + m[1][1] * y + m[1][2] * z + m[1][3],
      m[2][0] * x + m[2][1] * y + m[2][2] * z + m[2][3],
    );
    const tl = xform(x0, y0, depth);
    const tr = xform(x1, y0, depth);
    const br = xform(x1, y1, depth);
    const bl = xform(x0, y1, depth);

    const geom = new THREE.BufferGeometry();
    geom.setAttribute('position', new THREE.BufferAttribute(new Float32Array([
      tl.x, tl.y, tl.z, tr.x, tr.y, tr.z, br.x, br.y, br.z,
      tl.x, tl.y, tl.z, br.x, br.y, br.z, bl.x, bl.y, bl.z,
    ]), 3));
    geom.setAttribute('uv', new THREE.BufferAttribute(new Float32Array([
      0, 1, 1, 1, 1, 0,
      0, 1, 1, 0, 0, 0,
    ]), 2));

    const applyTex = (tex) => {
      tex.colorSpace = THREE.SRGBColorSpace;
      const mat = new THREE.MeshBasicMaterial({
        map: tex,
        side: THREE.DoubleSide,
        transparent: true,
        opacity: 0.94,
      });
      if (this.selectedPhotoMesh) {
        this.posesMain.remove(this.selectedPhotoMesh);
        this.selectedPhotoMesh.geometry.dispose();
        this.selectedPhotoMesh.material.dispose();
      }
      this.selectedPhotoMesh = new THREE.Mesh(geom, mat);
      this.selectedPhotoMesh.renderOrder = 3;
      this.posesMain.add(this.selectedPhotoMesh);
    };

    if (this.textureCache.has(frame.rgb_url)) {
      applyTex(this.textureCache.get(frame.rgb_url));
    } else {
      this.textureLoader.load(frame.rgb_url, (tex) => {
        this.textureCache.set(frame.rgb_url, tex);
        const cur = getActiveFrame();
        if (cur && cur.rgb_url === frame.rgb_url) applyTex(tex);
      });
    }
  }

  _makeLabelSprite(text, bgHex, textHex, scaleFactor) {
    const c = document.createElement('canvas');
    c.width = 64;
    c.height = 40;
    const ctx = c.getContext('2d');
    ctx.fillStyle = bgHex;
    ctx.beginPath();
    ctx.roundRect(4, 4, 56, 32, 10);
    ctx.fill();
    ctx.strokeStyle = textHex;
    ctx.lineWidth = 3;
    ctx.stroke();
    ctx.fillStyle = textHex;
    ctx.font = 'bold 20px Consolas, monospace';
    ctx.textAlign = 'center';
    ctx.textBaseline = 'middle';
    ctx.fillText(text, 32, 21);

    const tex = new THREE.CanvasTexture(c);
    tex.colorSpace = THREE.SRGBColorSpace;
    const spr = new THREE.Sprite(new THREE.SpriteMaterial({ map: tex, transparent: true, depthTest: false }));
    spr.scale.set(0.085 * scaleFactor, 0.054 * scaleFactor, 1);
    spr.renderOrder = 4;
    return spr;
  }

  configureScene(bounds, inputFrames, evalFrames, meta) {
    const allFrames = [...(inputFrames || []), ...(evalFrames || [])];
    const avgUp = new THREE.Vector3();
    for (const f of allFrames) {
      if (!f.pose_wc) continue;
      avgUp.x += -f.pose_wc[0][1];
      avgUp.y += -f.pose_wc[1][1];
      avgUp.z += -f.pose_wc[2][1];
    }
    if (avgUp.lengthSq() > 1e-4) avgUp.normalize();
    else avgUp.set(0, 1, 0);

    const q = new THREE.Quaternion();
    const targetUp = new THREE.Vector3(0, 1, 0);
    if (avgUp.dot(targetUp) < 0.85) q.setFromUnitVectors(avgUp, targetUp);
    this.rootMain.quaternion.copy(q);
    this.rootGt.quaternion.copy(q);
    this.rootMain.updateMatrixWorld(true);
    this.rootGt.updateMatrixWorld(true);

    if (bounds) {
      const rawCenter = new THREE.Vector3(...bounds.center);
      const rawMin = new THREE.Vector3(...bounds.min);
      const rawMax = new THREE.Vector3(...bounds.max);
      this.sceneCenter.copy(rawCenter).applyQuaternion(q);
      this.sceneRadius = Math.max(bounds.radius || 1.5, 0.5);

      const corners = [
        new THREE.Vector3(rawMin.x, rawMin.y, rawMin.z),
        new THREE.Vector3(rawMax.x, rawMin.y, rawMin.z),
        new THREE.Vector3(rawMin.x, rawMax.y, rawMin.z),
        new THREE.Vector3(rawMin.x, rawMin.y, rawMax.z),
        new THREE.Vector3(rawMax.x, rawMax.y, rawMax.z),
      ].map((v) => v.applyQuaternion(q));
      const minY = Math.min(...corners.map((v) => v.y));

      const gridScale = Math.max(1.0, this.sceneRadius / 3.5);
      this.gridMain.scale.setScalar(gridScale);
      this.gridGt.scale.setScalar(gridScale);
      this.gridMain.position.set(this.sceneCenter.x, minY - 0.04, this.sceneCenter.z);
      this.gridGt.position.copy(this.gridMain.position);
    }

    // Compute camera trajectory ring radius so frustums & starting camera are well-proportioned
    // even for huge outdoor scenes where distant trees/houses extend 20-30m away!
    const camPositions = [];
    for (const f of inputFrames || []) {
      if (!f.pose_wc) continue;
      camPositions.push(new THREE.Vector3(f.pose_wc[0][3], f.pose_wc[1][3], f.pose_wc[2][3]).applyQuaternion(q));
    }

    const avgCamPos = new THREE.Vector3();
    let camRingRadius = 1.2;
    if (camPositions.length > 0) {
      for (const p of camPositions) avgCamPos.add(p);
      avgCamPos.divideScalar(camPositions.length);
      let rSum = 0;
      for (const p of camPositions) rSum += p.distanceTo(avgCamPos);
      camRingRadius = Math.max(0.5, rSum / camPositions.length);
    }

    this.frustumDepthInput = THREE.MathUtils.clamp(camRingRadius * 0.14, 0.16, 0.34);
    this.frustumDepthEval = this.frustumDepthInput * 1.22;

    this.defaultTarget.copy(this.sceneCenter);
    if (camPositions.length > 0) {
      if (camPositions.length >= 30) {
        // Large walk-around indoor room or 360° outdoor scene:
        // Start right at an elevated vantage near frame 0 looking along frame 0's view into the scene!
        const p0 = camPositions[0];
        const f0 = inputFrames[0].pose_wc;
        const fwd0 = new THREE.Vector3(f0[0][2], f0[1][2], f0[2][2]).applyQuaternion(q).normalize();
        this.defaultCamPos.copy(p0).addScaledVector(fwd0, -camRingRadius * 0.25);
        this.defaultCamPos.y += Math.min(0.65, camRingRadius * 0.22);
        this.defaultTarget.copy(p0).addScaledVector(fwd0, THREE.MathUtils.clamp(camRingRadius * 1.4, 1.5, 4.5));
      } else {
        const dir = avgCamPos.clone().sub(this.sceneCenter);
        if (dir.lengthSq() < 0.05) dir.set(0.6, 0.5, 1.0);
        dir.normalize();
        const dist = Math.max(this.sceneRadius * 1.95, 1.85);
        this.defaultCamPos.copy(this.sceneCenter).addScaledVector(dir, dist);
        this.defaultCamPos.y = Math.max(this.defaultCamPos.y, this.sceneCenter.y + this.sceneRadius * 0.48);
      }
    } else {
      this.defaultCamPos.set(
        this.sceneCenter.x + this.sceneRadius * 1.7,
        this.sceneCenter.y + this.sceneRadius * 0.9,
        this.sceneCenter.z + this.sceneRadius * 1.7,
      );
    }

    if (meta?.intrinsics?.fy && meta?.intrinsics?.height) {
      const fovRad = 2 * Math.atan(meta.intrinsics.height / (2 * meta.intrinsics.fy));
      this.defaultFov = THREE.MathUtils.clamp(THREE.MathUtils.radToDeg(fovRad), 38, 72);
    }

    this._buildPosesAndTrajectory(inputFrames, evalFrames, meta?.intrinsics);
    this.resetCamera(false);
  }

  _buildPosesAndTrajectory(inputFrames, evalFrames, intrinsics) {
    this._clearGroup(this.posesMain);
    this._clearGroup(this.posesGt);
    this.selectedPhotoMesh = null;
    this.pickTargets = [];
    this.frustumEntries = [];

    const fx = intrinsics?.fx || 530;
    const fy = intrinsics?.fy || 527;
    const cx = intrinsics?.cx || 320;
    const cy = intrinsics?.cy || 240;
    const w = intrinsics?.width || 640;
    const h = intrinsics?.height || 480;

    // 1. Input Camera Trajectory Polyline
    const trajPts = [];
    for (const f of inputFrames || []) {
      if (!f.pose_wc) continue;
      trajPts.push(new THREE.Vector3(f.pose_wc[0][3], f.pose_wc[1][3], f.pose_wc[2][3]));
    }
    if (trajPts.length >= 2) {
      const trajGeom = new THREE.BufferGeometry().setFromPoints(trajPts);
      const trajMat = new THREE.LineBasicMaterial({ color: 0x38bdf8, transparent: true, opacity: 0.82 });
      this.posesMain.add(new THREE.Line(trajGeom, trajMat));
      this.posesGt.add(new THREE.Line(trajGeom.clone(), trajMat.clone()));
    }

    const numInputs = (inputFrames || []).length;
    // Keep numbered labels readable on large 48-64 frame trajectories by labeling every Nth input + all evals
    const inputLabelStride = numInputs > 28 ? 4 : 1;
    const badgeScale = THREE.MathUtils.clamp(this.frustumDepthInput / 0.21, 0.85, 2.0);

    const addFrustum = (frame, split) => {
      if (!frame.pose_wc) return;
      const isEval = split === 'eval';
      const depth = isEval ? this.frustumDepthEval : this.frustumDepthInput;
      const x0 = ((0 - cx) / fx) * depth;
      const x1 = ((w - cx) / fx) * depth;
      const y0 = ((0 - cy) / fy) * depth;
      const y1 = ((h - cy) / fy) * depth;

      const m = frame.pose_wc;
      const xform = (x, y, z) => new THREE.Vector3(
        m[0][0] * x + m[0][1] * y + m[0][2] * z + m[0][3],
        m[1][0] * x + m[1][1] * y + m[1][2] * z + m[1][3],
        m[2][0] * x + m[2][1] * y + m[2][2] * z + m[2][3],
      );

      const o = xform(0, 0, 0);
      const tl = xform(x0, y0, depth);
      const tr = xform(x1, y0, depth);
      const br = xform(x1, y1, depth);
      const bl = xform(x0, y1, depth);
      const topMid = tl.clone().lerp(tr, 0.5);
      const upTip = xform((x0 + x1) * 0.5, y0 - (y1 - y0) * 0.22, depth);

      const lineGeom = new THREE.BufferGeometry().setFromPoints([
        o, tl, o, tr, o, br, o, bl,
        tl, tr, tr, br, br, bl, bl, tl,
        topMid, upTip,
      ]);
      const baseColor = isEval ? 0xf59e0b : 0x22d3ee;

      const linesMain = new THREE.LineSegments(
        lineGeom,
        new THREE.LineBasicMaterial({ color: baseColor, transparent: true, opacity: isEval ? 0.85 : 0.55 }),
      );
      const linesGt = new THREE.LineSegments(
        lineGeom.clone(),
        new THREE.LineBasicMaterial({ color: baseColor, transparent: true, opacity: isEval ? 0.85 : 0.55 }),
      );
      this.posesMain.add(linesMain);
      this.posesGt.add(linesGt);

      const dotGeom = new THREE.SphereGeometry((isEval ? 0.018 : 0.013) * badgeScale, 8, 8);
      const dotMain = new THREE.Mesh(dotGeom, new THREE.MeshBasicMaterial({ color: baseColor }));
      dotMain.position.copy(o);
      this.posesMain.add(dotMain);

      if (isEval || frame.index % inputLabelStride === 0 || frame.index === numInputs - 1) {
        const upDir = new THREE.Vector3(-m[0][1], -m[1][1], -m[2][1]).normalize();
        const spr = this._makeLabelSprite(
          isEval ? `E${frame.index + 1}` : `${frame.index + 1}`,
          isEval ? 'rgba(42, 24, 6, 0.9)' : 'rgba(6, 26, 38, 0.9)',
          isEval ? '#fde68a' : '#a5f3fc',
          badgeScale,
        );
        spr.position.copy(o).addScaledVector(upDir, 0.055 * badgeScale);
        this.posesMain.add(spr);
      }

      const qGeom = new THREE.BufferGeometry();
      qGeom.setAttribute('position', new THREE.BufferAttribute(new Float32Array([
        tl.x, tl.y, tl.z, tr.x, tr.y, tr.z, br.x, br.y, br.z,
        tl.x, tl.y, tl.z, br.x, br.y, br.z, bl.x, bl.y, bl.z,
      ]), 3));
      const hitMesh = new THREE.Mesh(
        qGeom,
        new THREE.MeshBasicMaterial({
          color: baseColor,
          transparent: true,
          opacity: isEval ? 0.14 : 0.05,
          side: THREE.DoubleSide,
          depthWrite: false,
        }),
      );
      this.posesMain.add(hitMesh);

      const entry = { frame, split, linesMain, linesGt, hitMesh };
      hitMesh.userData.entry = entry;
      this.pickTargets.push(hitMesh);
      this.frustumEntries.push(entry);
    };

    for (const f of inputFrames || []) addFrustum(f, 'input');
    for (const f of evalFrames || []) addFrustum(f, 'eval');

    this.posesMain.visible = state.showPoses;
    this.posesGt.visible = state.showPoses;
  }

  _clearGroup(group) {
    while (group.children.length > 0) {
      const c = group.children.pop();
      if (c.geometry) c.geometry.dispose();
      if (c.material) {
        if (c.material.map && !Array.from(this.textureCache.values()).includes(c.material.map)) {
          c.material.map.dispose();
        }
        c.material.dispose();
      }
    }
  }

  _clearMethodRenderables() {
    if (this.splatLayer) {
      this.rootMain.remove(this.splatLayer.mesh);
      this.splatLayer.dispose();
      this.splatLayer = null;
    }
    if (this.methodMesh) {
      this.rootMain.remove(this.methodMesh);
      this.methodMesh.geometry.dispose();
      this.methodMesh.material.dispose();
      this.methodMesh = null;
    }
    if (this.methodPoints) {
      this.rootMain.remove(this.methodPoints);
      this.methodPoints.geometry.dispose();
      this.methodPoints.material.dispose();
      this.methodPoints = null;
    }
  }

  _clearUnderlayMesh() {
    if (this.underlayMesh) {
      this.rootMain.remove(this.underlayMesh);
      this.underlayMesh.geometry.dispose();
      this.underlayMesh.material.dispose();
      this.underlayMesh = null;
    }
  }

  _buildTriangleMesh(parsedMesh, texture, isUnderlay = false) {
    const vCount = parsedMesh.numVerts;
    const geom = new THREE.BufferGeometry();
    geom.setAttribute('position', new THREE.BufferAttribute(parsedMesh.positions, 3));
    geom.setIndex(new THREE.BufferAttribute(parsedMesh.indices, 1));

    if (parsedMesh.uvs) {
      geom.setAttribute('uv', new THREE.BufferAttribute(parsedMesh.uvs, 2));
    } else {
      geom.setAttribute('uv', new THREE.BufferAttribute(new Float32Array(vCount * 2), 2));
    }

    if (parsedMesh.colors) {
      geom.setAttribute('color', new THREE.BufferAttribute(parsedMesh.colors, 3, true));
    } else {
      const white = new Uint8Array(vCount * 3);
      white.fill(210);
      geom.setAttribute('color', new THREE.BufferAttribute(white, 3, true));
    }

    if (parsedMesh.normals) {
      geom.setAttribute('normal', new THREE.BufferAttribute(parsedMesh.normals, 3));
    } else {
      geom.computeVertexNormals();
    }

    const errArr = parsedMesh.gtErrorM || new Float32Array(vCount);
    geom.setAttribute('aError', new THREE.BufferAttribute(errArr, 1));
    geom.computeBoundingSphere();

    const hasMap = Boolean(texture && parsedMesh.uvs);
    const mat = new THREE.ShaderMaterial({
      vertexShader: MESH_VS,
      fragmentShader: MESH_FS,
      vertexColors: true,
      side: THREE.DoubleSide,
      depthTest: true,
      depthWrite: true,
      uniforms: {
        uMap: { value: hasMap ? texture : this._dummyWhiteTex },
        uHasMap: { value: hasMap ? 1 : 0 },
        uColorMode: { value: !isUnderlay && state.colorMode === 'error' ? 1 : 0 },
        uHeatmapMaxM: { value: state.heatmapMaxCm / 100.0 },
        uDepthBiasM: { value: isUnderlay ? 0.025 : 0.0 },
      },
    });
    const mesh = new THREE.Mesh(geom, mat);
    mesh.frustumCulled = false;
    mesh.renderOrder = 0;
    return mesh;
  }

  setMethodMesh(parsedMesh, texture) {
    this._clearMethodRenderables();
    this._clearUnderlayMesh();
    if (!parsedMesh) return;
    this.methodMesh = this._buildTriangleMesh(parsedMesh, texture, false);
    this.rootMain.add(this.methodMesh);
    this.syncUniforms();
  }

  setUnderlayMesh(parsedMesh, texture) {
    this._clearUnderlayMesh();
    if (!parsedMesh) return;
    this.underlayMesh = this._buildTriangleMesh(parsedMesh, texture, true);
    this.underlayMesh.visible = Boolean(state.showMeshUnderlay && this.splatLayer);
    this.rootMain.add(this.underlayMesh);
    this.syncUniforms();
  }

  _buildPointCloudMesh(parsed, isGt = false) {
    const geom = new THREE.BufferGeometry();
    geom.setAttribute('position', new THREE.BufferAttribute(parsed.positions, 3));
    geom.setAttribute('color', new THREE.BufferAttribute(parsed.colors, 3, true));
    geom.setAttribute('aError', new THREE.BufferAttribute(parsed.gtErrorM, 1));
    geom.computeBoundingSphere();

    const mat = new THREE.ShaderMaterial({
      vertexShader: POINT_VS,
      fragmentShader: POINT_FS,
      vertexColors: true,
      transparent: true,
      depthWrite: true,
      uniforms: {
        uPointSize: { value: state.pointSize },
        uPixelRatio: { value: this.renderer.getPixelRatio() },
        uHeatmapMaxM: { value: state.heatmapMaxCm / 100.0 },
        uColorMode: { value: !isGt && state.colorMode === 'error' ? 1 : 0 },
      },
    });
    const pts = new THREE.Points(geom, mat);
    pts.frustumCulled = false;
    return pts;
  }

  setMethodSplats(parsedSplats) {
    this._clearMethodRenderables();
    if (!parsedSplats) return;
    this.splatLayer = new GaussianSplatLayer(parsedSplats);
    this.rootMain.add(this.splatLayer.mesh);
    this.syncUniforms();
    this.splatLayer.sortIfNeeded(this.camera, this.rootMain);
  }

  setMethodPointCloud(parsed) {
    this._clearMethodRenderables();
    if (!parsed) return;
    this.methodPoints = this._buildPointCloudMesh(parsed, false);
    this.rootMain.add(this.methodPoints);
    this.syncUniforms();
  }

  setGtPointCloud(parsed) {
    if (this.gtPoints) {
      this.rootGt.remove(this.gtPoints);
      this.gtPoints.geometry.dispose();
      this.gtPoints.material.dispose();
      this.gtPoints = null;
    }
    if (!parsed) return;
    this.gtPoints = this._buildPointCloudMesh(parsed, true);
    this.rootGt.add(this.gtPoints);
    this.syncUniforms();
  }

  syncUniforms() {
    const pr = this.renderer.getPixelRatio();
    if (this.splatLayer) {
      const u = this.splatLayer.mesh.material.uniforms;
      u.uHeatmapMaxM.value = state.heatmapMaxCm / 100.0;
      u.uColorMode.value = state.colorMode === 'error' ? 1 : 0;
    }
    if (this.methodMesh) {
      const u = this.methodMesh.material.uniforms;
      u.uHeatmapMaxM.value = state.heatmapMaxCm / 100.0;
      u.uColorMode.value = state.colorMode === 'error' ? 1 : 0;
    }
    if (this.underlayMesh) {
      this.underlayMesh.visible = Boolean(state.showMeshUnderlay && this.splatLayer);
      const u = this.underlayMesh.material.uniforms;
      u.uHeatmapMaxM.value = state.heatmapMaxCm / 100.0;
      u.uColorMode.value = state.colorMode === 'error' ? 1 : 0;
    }
    if (this.methodPoints) {
      const u = this.methodPoints.material.uniforms;
      u.uPointSize.value = state.pointSize;
      u.uPixelRatio.value = pr;
      u.uHeatmapMaxM.value = state.heatmapMaxCm / 100.0;
      u.uColorMode.value = state.colorMode === 'error' ? 1 : 0;
    }
    if (this.gtPoints) {
      this.gtPoints.material.uniforms.uPointSize.value = state.pointSize;
      this.gtPoints.material.uniforms.uPixelRatio.value = pr;
    }
    this.posesMain.visible = state.showPoses;
    this.posesGt.visible = state.showPoses;
    this._updateAspect();
  }

  resetCamera(animate = true) {
    this.flyTo(this.defaultCamPos, this.defaultTarget, new THREE.Vector3(0, 1, 0), this.defaultFov, animate ? 520 : 0);
  }

  flyToPoseWc(poseWc, intrinsics, animate = true) {
    if (!poseWc) return;
    this.rootMain.updateMatrixWorld(true);
    const q = this.rootMain.quaternion;

    const camPos = new THREE.Vector3(poseWc[0][3], poseWc[1][3], poseWc[2][3]).applyQuaternion(q);
    const fwd = new THREE.Vector3(poseWc[0][2], poseWc[1][2], poseWc[2][2]).applyQuaternion(q).normalize();
    const up = new THREE.Vector3(-poseWc[0][1], -poseWc[1][1], -poseWc[2][1]).applyQuaternion(q).normalize();

    const toCenter = this.sceneCenter.clone().sub(camPos);
    const projDist = THREE.MathUtils.clamp(toCenter.dot(fwd), 0.55, Math.max(this.sceneRadius * 2.2, 2.8));
    const target = camPos.clone().addScaledVector(fwd, projDist);

    let fov = this.defaultFov;
    if (intrinsics?.fy && intrinsics?.height) {
      fov = THREE.MathUtils.clamp(THREE.MathUtils.radToDeg(2 * Math.atan(intrinsics.height / (2 * intrinsics.fy))), 32, 82);
    }
    this.flyTo(camPos, target, up, fov, animate ? 580 : 0);
  }

  flyTo(toPos, toTarget, toUp, toFov, durationMs = 560) {
    if (durationMs <= 0) {
      this.flyAnim = null;
      this.camera.position.copy(toPos);
      this.camera.up.copy(toUp).normalize();
      this.camera.fov = toFov;
      this.camera.updateProjectionMatrix();
      this.controls.target.copy(toTarget);
      this.controls.update();
      return;
    }
    this.flyAnim = {
      start: performance.now(),
      duration: durationMs,
      fromPos: this.camera.position.clone(),
      toPos: toPos.clone(),
      fromTarget: this.controls.target.clone(),
      toTarget: toTarget.clone(),
      fromUp: this.camera.up.clone().normalize(),
      toUp: toUp.clone().normalize(),
      fromFov: this.camera.fov,
      toFov: toFov,
    };
  }

  resize() {
    const w = Math.max(1, this.container.clientWidth);
    const h = Math.max(1, this.container.clientHeight);
    this.renderer.setSize(w, h, false);
    this._updateAspect();
  }

  _updateAspect() {
    const w = Math.max(1, this.container.clientWidth);
    const h = Math.max(1, this.container.clientHeight);
    this.camera.aspect = state.splitView ? (w * 0.5) / h : w / h;
    this.camera.updateProjectionMatrix();
  }

  _stepFly(now) {
    if (!this.flyAnim) return;
    const a = this.flyAnim;
    const raw = Math.min(1, (now - a.start) / a.duration);
    const t = raw < 0.5 ? 4 * raw * raw * raw : 1 - Math.pow(-2 * raw + 2, 3) / 2;
    this.camera.position.lerpVectors(a.fromPos, a.toPos, t);
    this.controls.target.lerpVectors(a.fromTarget, a.toTarget, t);
    this.camera.up.lerpVectors(a.fromUp, a.toUp, t).normalize();
    this.camera.fov = THREE.MathUtils.lerp(a.fromFov, a.toFov, t);
    this.camera.updateProjectionMatrix();
    if (raw >= 1) this.flyAnim = null;
  }

  _updateViewerHud(now) {
    if (now - this._lastHudTime < 90) return;
    this._lastHudTime = now;
    const p = this.camera.position;
    const hud = document.getElementById('viewer-pos-hud');
    if (hud) {
      hud.textContent = `当前视野位置: X ${fmtSigned(p.x)} · Y ${fmtSigned(p.y)} · Z ${fmtSigned(p.z)} m`;
    }
  }

  _animate() {
    requestAnimationFrame(() => this._animate());
    const now = performance.now();
    const dt = Math.min(0.08, (now - this._lastTime) / 1000);
    this._lastTime = now;

    this._stepFly(now);
    this._stepKeyboardMove(dt);
    this.controls.update();
    this._updateViewerHud(now);

    const w = this.container.clientWidth;
    const h = this.container.clientHeight;
    if (w <= 0 || h <= 0) return;

    if (this.splatLayer) {
      this.splatLayer.sortIfNeeded(this.camera, this.rootMain);
      if (this.splatLayer.hasSh) {
        // Compute camera position in dataset world space for exact SH2 view direction
        const invQ = this.rootMain.quaternion.clone().invert();
        this.splatLayer.mesh.material.uniforms.uCamWorldPos.value.copy(this.camera.position).applyQuaternion(invQ);
      }
    }

    if (state.splitView) {
      const halfW = Math.floor(w / 2);
      if (this.splatLayer) {
        this.splatLayer.mesh.material.uniforms.uViewport.value.set(halfW, h);
      }
      this.renderer.setScissorTest(true);
      this.renderer.setViewport(0, 0, halfW, h);
      this.renderer.setScissor(0, 0, halfW, h);
      this.renderer.render(this.sceneMain, this.camera);

      this.renderer.setViewport(halfW, 0, w - halfW, h);
      this.renderer.setScissor(halfW, 0, w - halfW, h);
      this.renderer.render(this.sceneGt, this.camera);
      this.renderer.setScissorTest(false);
    } else {
      if (this.splatLayer) {
        this.splatLayer.mesh.material.uniforms.uViewport.value.set(w, h);
      }
      this.renderer.setScissorTest(false);
      this.renderer.setViewport(0, 0, w, h);
      this.renderer.render(this.sceneMain, this.camera);
    }
  }
}

// ---------------------------------------------------------------------------
// Binary Loaders: SC3D (Point Cloud) & SCGS (3D Gaussian Splats)
// ---------------------------------------------------------------------------

function parseSC3D(buffer) {
  const view = new DataView(buffer);
  const magic = String.fromCharCode(view.getUint8(0), view.getUint8(1), view.getUint8(2), view.getUint8(3));
  if (magic !== 'SC3D') throw new Error(`Invalid SC3D magic: ${magic}`);
  const numPoints = view.getUint32(8, true);

  let off = 40;
  const positions = new Float32Array(buffer, off, numPoints * 3);
  off += numPoints * 3 * 4;
  const colors = new Uint8Array(buffer, off, numPoints * 3);
  const colBytes = numPoints * 3;
  off += colBytes + ((4 - (colBytes % 4)) % 4);
  const gtErrorM = new Float32Array(buffer, off, numPoints);
  off += numPoints * 4;
  const confidence = new Float32Array(buffer, off, numPoints);
  return { numPoints, positions, colors, gtErrorM, confidence };
}

function parseSCGS(buffer) {
  const view = new DataView(buffer);
  const magic = String.fromCharCode(view.getUint8(0), view.getUint8(1), view.getUint8(2), view.getUint8(3));
  if (magic !== 'SCGS') throw new Error(`Invalid SCGS magic: ${magic}`);
  const numSplats = view.getUint32(8, true);
  const flags = view.getUint32(12, true);

  let off = 40;
  const means = new Float32Array(buffer, off, numSplats * 3);
  off += numSplats * 3 * 4;
  const scales = new Float32Array(buffer, off, numSplats * 3);
  off += numSplats * 3 * 4;
  const quats = new Float32Array(buffer, off, numSplats * 4);
  off += numSplats * 4 * 4;
  const rgba = new Uint8Array(buffer, off, numSplats * 4);
  off += numSplats * 4;
  const gtErrorM = new Float32Array(buffer, off, numSplats);
  off += numSplats * 4;

  let shScale = 0.0;
  let shU8 = null;
  if ((flags & 4) !== 0 && buffer.byteLength >= off + 4 + numSplats * 24) {
    shScale = view.getFloat32(off, true);
    off += 4;
    shU8 = new Uint8Array(buffer, off, numSplats * 24);
  }

  return { numSplats, flags, means, scales, quats, rgba, gtErrorM, shScale, shU8 };
}

async function fetchPointCloud(sceneId, methodId) {
  const key = `${sceneId}:${methodId}`;
  if (state.pointCloudCache.has(key)) return state.pointCloudCache.get(key);
  const resp = await fetch(`/api/pointcloud/${encodeURIComponent(methodId)}?scene_id=${encodeURIComponent(sceneId)}&format=binary`);
  if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
  const parsed = parseSC3D(await resp.arrayBuffer());
  state.pointCloudCache.set(key, parsed);
  return parsed;
}

function parseSCMS(buffer) {
  const view = new DataView(buffer);
  const magic = String.fromCharCode(view.getUint8(0), view.getUint8(1), view.getUint8(2), view.getUint8(3));
  if (magic !== 'SCMS') throw new Error(`Invalid SCMS magic: ${magic}`);
  const numVerts = view.getUint32(8, true);
  const numFaces = view.getUint32(12, true);
  const flags = view.getUint32(16, true);

  let payloadBytes = numVerts * 12 + numFaces * 12;
  if (flags & 1) payloadBytes += numVerts * 8;
  if (flags & 2) {
    const cb = numVerts * 3;
    payloadBytes += cb + ((4 - (cb % 4)) % 4);
  }
  if (flags & 4) payloadBytes += numVerts * 12;
  if (flags & 8) payloadBytes += numVerts * 4;

  // Auto-detect exact header size (supports both 20-byte and 44-byte SCMS v1 headers cleanly)
  const headerBytes = buffer.byteLength - payloadBytes;
  if (headerBytes !== 20 && headerBytes !== 44) {
    throw new Error(`SCMS byteLength mismatch: got ${buffer.byteLength}, payload ${payloadBytes}`);
  }
  let off = headerBytes;
  const positions = new Float32Array(buffer, off, numVerts * 3);
  off += numVerts * 3 * 4;
  const indices = new Uint32Array(buffer, off, numFaces * 3);
  off += numFaces * 3 * 4;

  let uvs = null;
  if (flags & 1) {
    uvs = new Float32Array(buffer, off, numVerts * 2);
    off += numVerts * 2 * 4;
  }
  let colors = null;
  if (flags & 2) {
    colors = new Uint8Array(buffer, off, numVerts * 3);
    const colBytes = numVerts * 3;
    off += colBytes + ((4 - (colBytes % 4)) % 4);
  }
  let normals = null;
  if (flags & 4) {
    normals = new Float32Array(buffer, off, numVerts * 3);
    off += numVerts * 3 * 4;
  }
  let gtErrorM = null;
  if (flags & 8) {
    gtErrorM = new Float32Array(buffer, off, numVerts);
    off += numVerts * 4;
  }
  return { numVerts, numFaces, flags, positions, indices, uvs, colors, normals, gtErrorM };
}

function loadMeshTextureAsync(url) {
  return new Promise((resolve) => {
    const loader = new THREE.TextureLoader();
    loader.load(
      url,
      (tex) => {
        tex.colorSpace = THREE.NoColorSpace;
        tex.flipY = true;
        tex.minFilter = THREE.LinearMipmapLinearFilter;
        tex.magFilter = THREE.LinearFilter;
        tex.anisotropy = 8;
        tex.needsUpdate = true;
        resolve(tex);
      },
      undefined,
      () => resolve(null),
    );
  });
}

async function fetchMesh(sceneId, methodId) {
  const key = `${sceneId}:${methodId}`;
  if (state.meshCache.has(key)) return state.meshCache.get(key);
  const resp = await fetch(`/api/mesh/${encodeURIComponent(methodId)}?scene_id=${encodeURIComponent(sceneId)}`);
  if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
  const parsed = parseSCMS(await resp.arrayBuffer());
  let texture = null;
  if (parsed.flags & 1) {
    texture = await loadMeshTextureAsync(
      `/api/mesh_texture/${encodeURIComponent(methodId)}?scene_id=${encodeURIComponent(sceneId)}`,
    );
  }
  const bundle = { parsed, texture };
  state.meshCache.set(key, bundle);
  return bundle;
}

async function fetchSplats(sceneId, methodId) {
  const key = `${sceneId}:${methodId}`;
  if (state.splatsCache.has(key)) return state.splatsCache.get(key);
  const resp = await fetch(`/api/splats/${encodeURIComponent(methodId)}?scene_id=${encodeURIComponent(sceneId)}`);
  if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
  const parsed = parseSCGS(await resp.arrayBuffer());
  state.splatsCache.set(key, parsed);
  return parsed;
}

// ---------------------------------------------------------------------------
// Pose Decomposition & Helpers
// ---------------------------------------------------------------------------

function poseToEulerDeg(poseWc) {
  if (!poseWc) return { x: 0, y: 0, z: 0, yaw: 0, pitch: 0, roll: 0 };
  const x = poseWc[0][3], y = poseWc[1][3], z = poseWc[2][3];
  const fx = poseWc[0][2], fy = poseWc[1][2], fz = poseWc[2][2];
  const ry = poseWc[1][0];
  const uy = -poseWc[1][1];
  const yaw = Math.atan2(fx, -fz) * (180 / Math.PI);
  const pitch = Math.asin(Math.max(-1, Math.min(1, fy))) * (180 / Math.PI);
  const roll = Math.atan2(ry, uy) * (180 / Math.PI);
  return { x, y, z, yaw, pitch, roll };
}

function getFramesForSplit(split) {
  if (!state.overview) return [];
  return split === 'eval' ? (state.overview.eval_frames || []) : (state.overview.input_frames || []);
}

function getActiveFrame() {
  const list = getFramesForSplit(state.activeSplit);
  return list[state.activeFrameIndex] || list[0] || null;
}

function methodLabel(m) {
  if (METHOD_SHORT_LABELS[m.method_id]) return METHOD_SHORT_LABELS[m.method_id];
  const raw = m.display_name_zh || m.display_name || m.method_id;
  const clean = String(raw).replace(/（[^）]*）/g, '').replace(/\([^)]*\)/g, '').trim() || raw;
  return (m.has_splats ? '✨ ' : '') + clean;
}

// ---------------------------------------------------------------------------
// Rendering UI Components
// ---------------------------------------------------------------------------

let viewport = null;

function setOverlay(visible, text = '') {
  const el = document.getElementById('viewport-overlay');
  el.hidden = !visible;
  if (text) document.getElementById('viewport-overlay-text').textContent = text;
}

function updateRenderModeBadge(mode, count, extra = '') {
  const badge = document.getElementById('render-mode-badge');
  if (!count) {
    badge.hidden = true;
    return;
  }
  badge.hidden = false;
  if (mode === '3dgs') {
    badge.className = 'render-mode-badge is-3dgs';
    badge.textContent = `✨ 3DGS 高斯泼溅${extra} · ${count.toLocaleString()} 椭球`;
  } else if (mode === 'mesh') {
    badge.className = 'render-mode-badge is-mesh';
    badge.textContent = `🧱 实心3D网格${extra} · ${count.toLocaleString()} 面`;
  } else {
    badge.className = 'render-mode-badge';
    badge.textContent = `• 3D 点云 · ${count.toLocaleString()} 点`;
  }
}

function renderSampleTabs() {
  const nav = document.getElementById('sample-tabs');
  nav.innerHTML = '';
  for (const s of state.scenes) {
    const btn = document.createElement('button');
    btn.className = `sample-tab${s.scene_id === state.activeSceneId ? ' active' : ''}`;
    const shortTitle = String(s.title || s.scene_id).replace(/\s*\([^)]*\)\s*/g, '').trim();
    const travelStr = s.camera_travel_m ? `·${Math.round(s.camera_travel_m)}m` : '';
    btn.innerHTML = `
      <span>${escapeHtml(shortTitle)}</span>
      <span class="sample-tab-badge">${s.num_input}入${travelStr}</span>
    `;
    btn.title = `${s.title}${s.subtitle ? ' — ' + s.subtitle : ''}`;
    btn.addEventListener('click', () => {
      if (s.scene_id !== state.activeSceneId) loadScene(s.scene_id);
    });
    nav.appendChild(btn);
  }
}

function renderActiveFrameCard() {
  const frame = getActiveFrame();
  if (!frame) return;

  document.getElementById('active-frame-img').src = frame.rgb_url || '';
  const badge = document.getElementById('active-frame-badge');
  if (state.activeSplit === 'eval') {
    badge.className = 'frame-badge badge-eval';
    badge.textContent = `留出验真 #${frame.index + 1} · ${frame.frame_id}`;
  } else {
    badge.className = 'frame-badge badge-in';
    badge.textContent = `输入 #${String(frame.index + 1).padStart(2, '0')} · ${frame.frame_id}`;
  }

  const p = poseToEulerDeg(frame.pose_wc);
  document.getElementById('pose-pos-readout').textContent =
    `X ${fmtSigned(p.x)} · Y ${fmtSigned(p.y)} · Z ${fmtSigned(p.z)}`;
  document.getElementById('pose-rot-readout').textContent =
    `偏航 ${fmtDeg(p.yaw)} · 俯仰 ${fmtDeg(p.pitch)} · 滚转 ${fmtDeg(p.roll)}`;

  const intr = state.overview?.meta?.intrinsics;
  if (intr) {
    document.getElementById('pose-intrinsics-readout').textContent =
      `焦距 fx ${intr.fx.toFixed(1)} · fy ${intr.fy.toFixed(1)} · ${intr.width}×${intr.height}`;
  }

  if (frame.pose_wc) {
    document.getElementById('pose-matrix-pre').textContent = frame.pose_wc
      .map((row) => '[ ' + row.map((v) => v.toFixed(3).padStart(7, ' ')).join('  ') + ' ]')
      .join('\n');
  }

  document.querySelectorAll('.thumb-card').forEach((el) => {
    const match = el.dataset.split === state.activeSplit && Number(el.dataset.index) === state.activeFrameIndex;
    el.classList.toggle('active', match);
    if (match) el.scrollIntoView({ block: 'nearest', behavior: 'smooth' });
  });

  if (viewport) viewport.refreshSelectionVisuals(frame, state.activeSplit);
}

function renderThumbGalleries() {
  const inputFrames = state.overview?.input_frames || [];
  const evalFrames = state.overview?.eval_frames || [];
  document.getElementById('input-count-label').textContent = `${inputFrames.length} 帧`;
  document.getElementById('eval-count-label').textContent = `${evalFrames.length} 帧`;

  const makeGrid = (containerId, frames, split) => {
    const grid = document.getElementById(containerId);
    grid.innerHTML = '';
    for (const f of frames) {
      const btn = document.createElement('button');
      btn.className = `thumb-card is-${split}`;
      btn.dataset.split = split;
      btn.dataset.index = String(f.index);
      const num = split === 'eval' ? `E${f.index + 1}` : `#${String(f.index + 1).padStart(2, '0')}`;
      btn.innerHTML = `<img src="${f.rgb_url}" alt="${f.frame_id}" loading="lazy" /><span class="thumb-num">${num}</span>`;
      btn.title = split === 'eval' ? `留出验真视角 #${f.index + 1}` : `建模输入画面 #${f.index + 1}`;
      btn.addEventListener('click', () => {
        state.activeSplit = split;
        state.activeFrameIndex = f.index;
        if (split === 'eval') state.selectedEvalFrameId = String(f.frame_id);
        renderActiveFrameCard();
      });
      btn.addEventListener('dblclick', () => {
        viewport.flyToPoseWc(f.pose_wc, state.overview?.meta?.intrinsics, true);
      });
      grid.appendChild(btn);
    }
  };
  makeGrid('input-thumb-grid', inputFrames, 'input');
  makeGrid('eval-thumb-grid', evalFrames, 'eval');
}

function renderMethodSwitcher() {
  const wrap = document.getElementById('method-switcher');
  wrap.innerHTML = '';
  for (const m of state.methods) {
    const btn = document.createElement('button');
    const isProd = PROD_ENGINE_IDS.has(m.method_id);
    const is3dgs = Boolean(m.has_splats || m.method_id === 'fast_3dgs' || m.method_id.startsWith('clean_') || m.method_id.includes('difix'));
    const isGt = Boolean(m.uses_gt_depth && !m.method_id.includes('arcore'));
    const isArcore = m.method_id.includes('arcore');
    btn.className = `method-pill${m.method_id === state.activeMethodId ? ' active' : ''}${isGt ? ' is-gt' : ''}${isProd ? ' is-prod' : (is3dgs ? ' is-3dgs' : '')}`;
    const dotClass = isProd ? 'dot-violet' : (is3dgs ? 'dot-emerald' : (isGt ? 'dot-amber' : (isArcore ? 'dot-slate' : 'dot-cyan')));
    btn.innerHTML = `<span class="dot ${dotClass}"></span><span>${escapeHtml(methodLabel(m))}</span>`;
    const lic = m.license ? ` [${m.license}]` : '';
    btn.title = `${m.description || m.display_name || m.method_id}${lic}`;
    btn.addEventListener('click', () => selectMethod(m.method_id));
    wrap.appendChild(btn);
  }
}

function renderStaticMethodKpis(m) {
  if (!m) return;
  const hasDenseGt = state.overview?.has_dense_gt_depth !== false;
  const hasGtCloud = state.overview?.has_gt_pointcloud !== false;

  document.getElementById('split-label-left').textContent = `左：${methodLabel(m)}`;
  document.getElementById('kpi-cost').textContent =
    `${fmtSec(m.build_time_sec)} · ${fmtNum(m.peak_vram_mb, 0)} MB`;
  document.getElementById('kpi-cost-sub').textContent = m.uses_gt_depth
    ? (m.method_id.includes('arcore') ? '160×90 低清模拟深度' : '真实深度融合参考上限')
    : (m.has_splats ? '纯 RGB+位姿 3DGS（零深度泄漏）' : '纯 RGB+位姿（零深度泄漏）');

  document.getElementById('kpi-psnr').textContent = `${fmtNum(m.eval_psnr, 2)} dB`;
  document.getElementById('kpi-psnr-sub').textContent =
    `SSIM ${fmtNum(m.eval_ssim, 3)} · 覆盖 ${fmtPct(m.observed_coverage)}`;

  // For outdoor scenes without dense GT depth, highlight photo fidelity card cleanly
  document.getElementById('kpi-card-fscore').classList.toggle('kpi-highlight', hasDenseGt);
  document.getElementById('kpi-card-psnr').classList.toggle('kpi-highlight', !hasDenseGt);

  if (!hasGtCloud) {
    document.getElementById('kpi-chamfer-title').textContent = '室外开阔场景';
    document.getElementById('kpi-chamfer').textContent = '无稠密深度真值';
    document.getElementById('kpi-chamfer-sub').textContent = '以留出真实照片 PSNR/SSIM 验真';
    document.getElementById('kpi-fscore-title').textContent = '3D 几何基元数';
    document.getElementById('kpi-fscore').textContent =
      (m.num_gaussians || m.num_points || 0).toLocaleString();
    document.getElementById('kpi-fscore-sub').textContent = m.has_splats ? '3DGS 高斯椭球数' : '重建 3D 点数';
    document.getElementById('live-ms-pill').textContent = '室外以实拍图验真';
  } else if (!hasDenseGt) {
    document.getElementById('kpi-chamfer-title').textContent = '相对稀疏参考偏差';
  } else {
    document.getElementById('kpi-chamfer-title').textContent = '与真实3D平均偏差';
  }
}

function updateErrorLegend() {
  const el = document.getElementById('error-legend');
  el.hidden = state.colorMode !== 'error';
  document.getElementById('legend-tau-text').textContent = `阈值 τ = ${state.thresholdCm.toFixed(1)} cm`;
  const pct = Math.min(100, Math.max(0, (state.thresholdCm / state.heatmapMaxCm) * 100));
  document.getElementById('legend-tau-tick').style.left = `${pct}%`;
}

// ---------------------------------------------------------------------------
// Live Backend Evaluation (/api/evaluate_live)
// ---------------------------------------------------------------------------

function scheduleLiveEval(immediate = false) {
  if (!state.activeSceneId || !state.activeMethodId) return;
  if (state.overview?.has_gt_pointcloud === false) return;
  if (state.liveEvalTimer) clearTimeout(state.liveEvalTimer);
  state.liveEvalTimer = setTimeout(runLiveEval, immediate ? 0 : 40);
}

async function runLiveEval() {
  if (!state.activeSceneId || !state.activeMethodId) return;
  if (state.overview?.has_gt_pointcloud === false) return;
  if (state.liveEvalAbort) state.liveEvalAbort.abort();
  state.liveEvalAbort = new AbortController();

  try {
    const resp = await fetch('/api/evaluate_live', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        scene_id: state.activeSceneId,
        method_id: state.activeMethodId,
        threshold_cm: state.thresholdCm,
      }),
      signal: state.liveEvalAbort.signal,
    });
    if (!resp.ok) return;
    const d = await resp.json();
    const hasDenseGt = state.overview?.has_dense_gt_depth !== false;
    document.getElementById('kpi-chamfer').textContent = `${(d.chamfer_dist_m * 100).toFixed(2)} cm`;
    document.getElementById('kpi-chamfer-sub').textContent = hasDenseGt
      ? `精度 ${(d.accuracy_m * 100).toFixed(2)}cm · 完整 ${(d.completeness_m * 100).toFixed(2)}cm`
      : 'COLMAP稀疏参考（室外以右侧实拍还原度为准）';
    document.getElementById('kpi-fscore-title').textContent = hasDenseGt
      ? `误差 ≤ ${Number(d.threshold_cm).toFixed(1)}cm 命中率`
      : `稀疏参考 ≤ ${Number(d.threshold_cm).toFixed(1)}cm`;
    document.getElementById('kpi-fscore').textContent = `${(d.fscore * 100).toFixed(1)}%`;
    document.getElementById('kpi-fscore-sub').textContent =
      `有效基元 ${d.kept_points.toLocaleString()} · 中位误差 ${(d.median_error_m * 100).toFixed(2)} cm`;
    document.getElementById('live-ms-pill').textContent = `实时 ${Number(d.compute_ms).toFixed(1)} ms`;
  } catch (err) {
    if (err.name !== 'AbortError') console.warn('Live eval error:', err);
  }
}

// ---------------------------------------------------------------------------
// AI Director Live Virtual Viewfinder Capture (/api/render_virtual)
// ---------------------------------------------------------------------------

async function captureVirtualViewfinder() {
  if (!state.activeSceneId || !state.activeMethodId) return;
  const card = document.getElementById('viewfinder-card');
  const poseText = document.getElementById('vf-pose-text');
  const statsText = document.getElementById('vf-stats-text');
  const imgEl = document.getElementById('vf-img');
  const tagEl = document.getElementById('vf-renderer-tag');
  const noticeEl = document.getElementById('vf-difix-notice');

  card.hidden = false;
  const wantDifix = Boolean(state.vfEnhanceDifix);
  noticeEl.hidden = !wantDifix;
  statsText.textContent = wantDifix
    ? '正在 RTX 4060 运行 3DGS + Difix3D+ 扩散精修...'
    : '正在 RTX 4060 上实时渲染当前机位...';

  const poseWc = viewport.getCurrentPoseWc();
  const p = poseToEulerDeg(poseWc);
  poseText.textContent =
    `位置 (${fmtSigned(p.x)}, ${fmtSigned(p.y)}, ${fmtSigned(p.z)})m · 偏航 ${fmtDeg(p.yaw)} 俯仰 ${fmtDeg(p.pitch)}`;

  const m = state.methodMap.get(state.activeMethodId);
  const baseRenderLabel = m?.has_splats
    ? '✨ 3DGS 实时取景'
    : (m?.has_mesh ? '🏭 纹理网格实时取景' : '点云视角预览');
  tagEl.textContent = wantDifix ? '✨ Difix3D+ 扩散精修' : baseRenderLabel;

  const intr = state.overview?.meta?.intrinsics;
  const reqW = intr?.width || 640;
  const reqH = intr?.height || 480;

  try {
    const resp = await fetch('/api/render_virtual', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        scene_id: state.activeSceneId,
        method_id: state.activeMethodId,
        pose_wc: poseWc,
        width: reqW,
        height: reqH,
        enhance_difix: wantDifix,
      }),
    });
    if (!resp.ok) {
      statsText.textContent = `取景渲染失败 (HTTP ${resp.status})`;
      return;
    }
    const data = await resp.json();
    state.vfData = data;
    state.vfShowMask = false;
    imgEl.src = data.image_data_url;
    const applied = Boolean(data.enhance_difix_applied);
    noticeEl.hidden = !applied;
    tagEl.textContent = applied ? '✨ Difix3D+ 扩散精修' : baseRenderLabel;
    const refPart = applied && data.difix_ref_frame_id ? ` · 参考 ${data.difix_ref_frame_id}` : '';
    statsText.textContent =
      `画面覆盖 ${fmtPct(data.observed_coverage)} · 耗时 ${fmtNum(data.render_time_ms, 1)} ms${refPart} · ${reqW}×${reqH}`;
  } catch (err) {
    statsText.textContent = `取景失败: ${err.message}`;
  }
}

// ---------------------------------------------------------------------------
// Modals: (1) Real Photo vs Model View  (2) All-Methods Metrics Table
// ---------------------------------------------------------------------------

function openPhotoModal() {
  document.getElementById('modal-photo').hidden = false;
  renderPhotoModalContent();
}

function renderPhotoModalContent() {
  const method = state.methodMap.get(state.activeMethodId);
  const perEval = method?.per_eval_frame || [];
  const tabs = document.getElementById('modal-eval-tabs');
  tabs.innerHTML = '';
  if (perEval.length === 0) return;

  if (!state.selectedEvalFrameId || !perEval.some((x) => String(x.frame_id) === String(state.selectedEvalFrameId))) {
    state.selectedEvalFrameId = String(perEval[0].frame_id);
  }

  let active = perEval[0];
  perEval.forEach((item, idx) => {
    const isAct = String(item.frame_id) === String(state.selectedEvalFrameId);
    if (isAct) active = item;
    const btn = document.createElement('button');
    btn.className = `modal-eval-btn${isAct ? ' active' : ''}`;
    btn.textContent = `验真视角 #${idx + 1} (${fmtNum(item.psnr, 1)} dB)`;
    btn.addEventListener('click', () => {
      state.selectedEvalFrameId = String(item.frame_id);
      renderPhotoModalContent();
    });
    tabs.appendChild(btn);
  });

  document.getElementById('modal-photo-title').textContent =
    `真实照片 vs 模型视角 · ${methodLabel(method)}`;
  document.getElementById('modal-photo-sub').textContent =
    `以下 ${perEval.length} 个机位从未参与建模，用来检验 3D 模型从全新角度观看是否与真实照片一致`;
  const bust = `?s=${encodeURIComponent(state.activeSceneId)}&m=${encodeURIComponent(state.activeMethodId)}`;
  document.getElementById('modal-img-gt').src = active.gt_url + bust;
  document.getElementById('modal-img-pred').src = active.pred_url + bust;
  document.getElementById('modal-img-mask').src = active.mask_url + bust;
  document.getElementById('modal-img-error').src = active.error_url + bust;

  document.getElementById('modal-mask-stat').textContent = `覆盖 ${fmtPct(active.observed_coverage)}`;
  document.getElementById('modal-err-stat').textContent = `MAE ${fmtNum(active.mae, 3)}`;
  document.getElementById('modal-eval-metrics').innerHTML = `
    <span class="m-chip"><b>PSNR</b>${fmtNum(active.psnr, 2)} dB</span>
    <span class="m-chip"><b>SSIM</b>${fmtNum(active.ssim, 3)}</span>
    <span class="m-chip"><b>覆盖</b>${fmtPct(active.observed_coverage)}</span>
  `;
}

function openTableModal() {
  document.getElementById('modal-table').hidden = false;
  const tbody = document.getElementById('modal-table-tbody');
  tbody.innerHTML = '';

  const sceneObj = state.scenes.find((s) => s.scene_id === state.activeSceneId);
  const hasDenseGt = state.overview?.has_dense_gt_depth !== false;
  document.getElementById('modal-table-title').textContent =
    `${sceneObj?.title || state.activeSceneId} · 全部 ${state.methods.length} 种方法指标对比`;

  const rgbOnly = state.methods.filter((m) => !m.uses_gt_depth);
  const bMin = (k) => {
    const arr = rgbOnly.map((m) => m[k]).filter((v) => typeof v === 'number' && Number.isFinite(v));
    return arr.length ? Math.min(...arr) : null;
  };
  const bMax = (k) => {
    const arr = rgbOnly.map((m) => m[k]).filter((v) => typeof v === 'number' && Number.isFinite(v));
    return arr.length ? Math.max(...arr) : null;
  };
  const bestCh = bMin('chamfer_dist_m');
  const bestF5 = bMax('fscore_5cm');
  const bestAbs = bMin('depth_abs_rel');
  const bestPsnr = bMax('eval_psnr');
  const bestSsim = bMax('eval_ssim');
  const bestLpips = bMin('eval_lpips') ?? bMin('lpips');
  const bestFloater = bMin('floater_ratio');
  const eq = (a, b) => a != null && b != null && Math.abs(a - b) < 1e-6;

  for (const m of state.methods) {
    const tr = document.createElement('tr');
    if (m.method_id === state.activeMethodId) tr.className = 'active-row';
    const isGt = Boolean(m.uses_gt_depth);
    const isArcore = m.method_id.includes('arcore');
    const isProd = PROD_ENGINE_IDS.has(m.method_id);
    const isDifix = m.method_id.includes('difix');
    const is3dgs = Boolean(m.has_splats || m.method_id === 'fast_3dgs' || m.method_id.startsWith('clean_') || isDifix);
    const tag = isArcore
      ? '<span class="tag tag-amber">模拟深度</span>'
      : isGt
        ? '<span class="tag tag-amber">真实深度参考</span>'
        : isProd
          ? `<span class="tag tag-cyan">🏭 工业引擎${m.license ? '·' + escapeHtml(m.license) : ''}</span>`
          : isDifix
            ? '<span class="tag tag-cyan">Difix3D+ 蒸馏</span>'
            : is3dgs
              ? '<span class="tag tag-cyan">纯 RGB · 3DGS</span>'
              : '<span class="tag tag-cyan">纯 RGB+位姿</span>';

    const countVal = m.num_gaussians || m.num_points;
    const depthCell = (hasDenseGt && m.depth_abs_rel != null) ? fmtNum(m.depth_abs_rel, 3) : '<span class="muted">N/A</span>';
    const lpipsVal = m.eval_lpips ?? m.lpips;
    const lpipsCell = lpipsVal != null ? fmtNum(lpipsVal, 3) : '<span class="muted">--</span>';
    const floaterCell = m.floater_ratio != null ? fmtPct(m.floater_ratio) : '<span class="muted">--</span>';
    const wallTvCell = m.wall_noise_tv_ratio != null ? `${fmtNum(m.wall_noise_tv_ratio, 2)}×` : '<span class="muted">--</span>';

    tr.innerHTML = `
      <td><strong>${escapeHtml(methodLabel(m))}</strong></td>
      <td>${tag}</td>
      <td class="num">${fmtSec(m.build_time_sec)}</td>
      <td class="num">${fmtNum(m.peak_vram_mb, 0)} MB</td>
      <td class="num">${countVal != null ? Number(countVal).toLocaleString() : '--'}</td>
      <td class="num ${!isGt && eq(m.chamfer_dist_m, bestCh) ? 'best-val' : ''}">${fmtCm(m.chamfer_dist_m)}</td>
      <td class="num">${fmtCm(m.accuracy_m)}</td>
      <td class="num">${fmtCm(m.completeness_m)}</td>
      <td class="num ${!isGt && eq(m.fscore_5cm, bestF5) ? 'best-val' : ''}">${fmtPct(m.fscore_5cm)}</td>
      <td class="num ${!isGt && hasDenseGt && eq(m.depth_abs_rel, bestAbs) ? 'best-val' : ''}">${depthCell}</td>
      <td class="num ${!isGt && eq(m.eval_psnr, bestPsnr) ? 'best-val' : ''}">${fmtNum(m.eval_psnr, 2)} dB</td>
      <td class="num ${!isGt && eq(m.eval_ssim, bestSsim) ? 'best-val' : ''}">${fmtNum(m.eval_ssim, 3)}</td>
      <td class="num ${!isGt && eq(lpipsVal, bestLpips) ? 'best-val' : ''}">${lpipsCell}</td>
      <td class="num ${!isGt && eq(m.floater_ratio, bestFloater) ? 'best-val' : ''}">${floaterCell}</td>
      <td class="num">${wallTvCell}</td>
      <td class="num">${fmtPct(m.observed_coverage)}</td>
    `;
    tr.addEventListener('click', () => {
      selectMethod(m.method_id);
      closeAllModals();
    });
    tbody.appendChild(tr);
  }
}

function closeAllModals() {
  document.getElementById('modal-photo').hidden = true;
  document.getElementById('modal-table').hidden = true;
}

// ---------------------------------------------------------------------------
// Scene & Method Loading Flow
// ---------------------------------------------------------------------------

function onFrustumClickedIn3D(split, index) {
  state.activeSplit = split;
  state.activeFrameIndex = index;
  const frame = getActiveFrame();
  if (split === 'eval' && frame) state.selectedEvalFrameId = String(frame.frame_id);
  renderActiveFrameCard();
  if (frame) viewport.flyToPoseWc(frame.pose_wc, state.overview?.meta?.intrinsics, true);
}

async function syncUnderlayMeshFor3dgs() {
  const btn = document.getElementById('btn-toggle-underlay');
  const underlayId = state.overview?.underlay_mesh_method_id;
  const isViewing3dgs = Boolean(viewport?.splatLayer);
  btn.hidden = !(isViewing3dgs && underlayId);
  btn.classList.toggle('active', Boolean(state.showMeshUnderlay && isViewing3dgs && underlayId));

  if (!isViewing3dgs || !underlayId || !state.showMeshUnderlay) {
    if (viewport?.underlayMesh) viewport.underlayMesh.visible = false;
    return;
  }
  try {
    const { parsed, texture } = await fetchMesh(state.activeSceneId, underlayId);
    viewport.setUnderlayMesh(parsed, texture);
    const m = state.methodMap.get(state.activeMethodId);
    if (viewport.splatLayer) {
      const shTxt = viewport.splatLayer.hasSh ? ' · SH2' : '';
      updateRenderModeBadge('3dgs', viewport.splatLayer.numSplats, `${shTxt} + 网格托底`);
    }
  } catch (err) {
    console.warn('Underlay mesh load failed:', err);
  }
}

async function selectMethod(methodId) {
  if (!methodId || !state.methodMap.has(methodId)) return;
  state.activeMethodId = methodId;
  const m = state.methodMap.get(methodId);

  renderMethodSwitcher();
  renderStaticMethodKpis(m);
  document.getElementById('viewfinder-card').hidden = true;

  if (m.has_mesh) {
    setOverlay(true, `正在加载「${methodLabel(m)}」实心纹理 3D 网格...`);
    try {
      const { parsed, texture } = await fetchMesh(state.activeSceneId, methodId);
      viewport.setMethodMesh(parsed, texture);
      updateRenderModeBadge('mesh', parsed.numFaces, texture ? ' · 实拍贴图' : ' · 顶点着色');
      await syncUnderlayMeshFor3dgs();
      setOverlay(false);
      scheduleLiveEval(true);
      return;
    } catch (err) {
      console.warn('Mesh load failed, falling back:', err);
    }
  }

  if (m.has_splats) {
    setOverlay(true, `正在加载「${methodLabel(m)}」3DGS 高斯场景...`);
    try {
      const splats = await fetchSplats(state.activeSceneId, methodId);
      viewport.setMethodSplats(splats);
      const shTxt = splats.shU8 ? ' · SH2' : '';
      updateRenderModeBadge('3dgs', splats.numSplats, state.showMeshUnderlay && state.overview?.underlay_mesh_method_id ? `${shTxt} + 网格托底` : shTxt);
      await syncUnderlayMeshFor3dgs();
      setOverlay(false);
      scheduleLiveEval(true);
      return;
    } catch (err) {
      console.warn('Splat load failed, falling back to pointcloud:', err);
    }
  }

  setOverlay(true, `正在加载「${methodLabel(m)}」3D 空间模型...`);
  try {
    const parsed = await fetchPointCloud(state.activeSceneId, methodId);
    viewport.setMethodPointCloud(parsed);
    updateRenderModeBadge('points', parsed.numPoints);
    await syncUnderlayMeshFor3dgs();
    setOverlay(false);
    scheduleLiveEval(true);
  } catch (err) {
    setOverlay(true, `加载 3D 模型失败: ${err.message}`);
  }
}

async function loadScene(sceneId) {
  state.activeSceneId = sceneId;
  state.activeSplit = 'input';
  state.activeFrameIndex = 0;
  state.selectedEvalFrameId = null;
  document.getElementById('viewfinder-card').hidden = true;
  renderSampleTabs();

  setOverlay(true, `正在加载样本 ${sceneId} 的输入画面与 3D 空间模型...`);
  try {
    const resp = await fetch(`/api/overview?scene_id=${encodeURIComponent(sceneId)}`);
    if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
    const ov = await resp.json();
    state.overview = ov;

    const methods = [...(ov.methods || [])].sort((a, b) => {
      const ia = METHOD_ORDER.indexOf(a.method_id);
      const ib = METHOD_ORDER.indexOf(b.method_id);
      return (ia === -1 ? 99 : ia) - (ib === -1 ? 99 : ib);
    });
    state.methods = methods;
    state.methodMap.clear();
    for (const m of methods) state.methodMap.set(m.method_id, m);

    state.heatmapMaxCm = ov.has_dense_gt_depth === false ? 50.0 : 10.0;
    const outdoorTag = ov.has_dense_gt_depth === false ? ' · 室外实拍验真' : '';
    document.getElementById('scene-meta-pill').textContent =
      `${ov.input_frames.length} 张输入 RGB+位姿 · ${ov.eval_frames.length} 张验真${outdoorTag}`;

    // Disable GT-dependent buttons gracefully if a scene has no GT point cloud
    const hasGtCloud = ov.has_gt_pointcloud !== false;
    const btnSplit = document.getElementById('btn-toggle-split');
    const btnErr = document.getElementById('btn-color-error');
    btnSplit.disabled = !hasGtCloud;
    btnErr.disabled = !hasGtCloud;
    if (!hasGtCloud) {
      if (state.splitView) {
        state.splitView = false;
        btnSplit.classList.remove('active');
        document.getElementById('split-overlay').hidden = true;
      }
      if (state.colorMode === 'error') {
        state.colorMode = 'rgb';
        document.querySelectorAll('[data-color-mode]').forEach((b) =>
          b.classList.toggle('active', b.dataset.colorMode === 'rgb'),
        );
        updateErrorLegend();
      }
    }

    viewport.configureScene(ov.scene_bounds, ov.input_frames, ov.eval_frames, ov.meta);
    renderThumbGalleries();
    renderActiveFrameCard();

    if (hasGtCloud) {
      fetchPointCloud(sceneId, 'gt')
        .then((gtParsed) => viewport.setGtPointCloud(gtParsed))
        .catch((e) => console.warn('GT load failed:', e));
    } else {
      viewport.setGtPointCloud(null);
    }

    renderMethodSwitcher();
    if (methods.length > 0) {
      // Always prefer fast_3dgs when switching to a scene that has 3DGS!
      const preferred =
        (methods.find((m) => m.has_splats || m.method_id === 'fast_3dgs')?.method_id)
        || (state.activeMethodId && state.methodMap.has(state.activeMethodId) ? state.activeMethodId : null)
        || methods[0].method_id;
      await selectMethod(preferred);
    } else if (hasGtCloud) {
      const gtParsed = await fetchPointCloud(sceneId, 'gt');
      viewport.setMethodPointCloud(gtParsed);
      updateRenderModeBadge('points', gtParsed.numPoints);
      setOverlay(false);
    } else {
      setOverlay(true, '当前样本建模输出尚未生成，请稍候点击右上角「刷新」');
    }
  } catch (err) {
    setOverlay(true, `加载样本失败: ${err.message}`);
  }
}

async function bootstrap(forceReload = false) {
  setOverlay(true, '正在获取测试样本列表...');
  try {
    if (forceReload) {
      state.pointCloudCache.clear();
      state.splatsCache.clear();
      state.meshCache.clear();
      await fetch('/api/reload', { method: 'POST' });
    }
    const resp = await fetch('/api/scenes');
    if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
    const data = await resp.json();
    state.scenes = data.scenes || [];
    const targetScene =
      (state.activeSceneId && state.scenes.some((s) => s.scene_id === state.activeSceneId)
        ? state.activeSceneId
        : (state.scenes.find((s) => s.scene_id === 'scene_03' && s.has_outputs)?.scene_id || data.default_scene_id))
      || 'scene_01';
    await loadScene(targetScene);
  } catch (err) {
    setOverlay(true, `连接后端失败: ${err.message}`);
  }
}

// ---------------------------------------------------------------------------
// Wire UI Events
// ---------------------------------------------------------------------------

function bindUI() {
  document.getElementById('btn-reload').addEventListener('click', () => bootstrap(true));

  const stepFrame = (delta) => {
    const list = getFramesForSplit(state.activeSplit);
    if (!list.length) return;
    state.activeFrameIndex = (state.activeFrameIndex + delta + list.length) % list.length;
    renderActiveFrameCard();
  };
  document.getElementById('btn-prev-frame').addEventListener('click', () => stepFrame(-1));
  document.getElementById('btn-next-frame').addEventListener('click', () => stepFrame(1));

  document.getElementById('btn-locate-pose').addEventListener('click', () => {
    const frame = getActiveFrame();
    if (frame) viewport.flyToPoseWc(frame.pose_wc, state.overview?.meta?.intrinsics, true);
  });

  document.querySelectorAll('[data-color-mode]').forEach((btn) => {
    btn.addEventListener('click', () => {
      if (btn.disabled) return;
      state.colorMode = btn.dataset.colorMode;
      document.querySelectorAll('[data-color-mode]').forEach((b) => b.classList.toggle('active', b === btn));
      viewport.syncUniforms();
      updateErrorLegend();
    });
  });

  document.getElementById('btn-toggle-split').addEventListener('click', (e) => {
    if (e.currentTarget.disabled) return;
    state.splitView = !state.splitView;
    e.currentTarget.classList.toggle('active', state.splitView);
    document.getElementById('split-overlay').hidden = !state.splitView;
    viewport.syncUniforms();
  });

  document.getElementById('btn-toggle-underlay').addEventListener('click', async () => {
    state.showMeshUnderlay = !state.showMeshUnderlay;
    await syncUnderlayMeshFor3dgs();
    if (!state.showMeshUnderlay && viewport.splatLayer) {
      updateRenderModeBadge('3dgs', viewport.splatLayer.numSplats, viewport.splatLayer.hasSh ? ' · SH2' : '');
    }
  });

  document.getElementById('chk-show-poses').addEventListener('change', (e) => {
    state.showPoses = e.target.checked;
    viewport.syncUniforms();
  });

  document.getElementById('btn-reset-view').addEventListener('click', () => viewport.resetCamera(true));

  // AI Director live virtual viewfinder capture
  document.getElementById('btn-virtual-capture').addEventListener('click', () => captureVirtualViewfinder());
  document.getElementById('btn-vf-reshoot').addEventListener('click', () => captureVirtualViewfinder());
  document.getElementById('chk-vf-difix').addEventListener('change', (e) => {
    state.vfEnhanceDifix = e.target.checked;
    if (!document.getElementById('viewfinder-card').hidden) {
      captureVirtualViewfinder();
    }
  });
  document.getElementById('btn-vf-close').addEventListener('click', () => {
    document.getElementById('viewfinder-card').hidden = true;
  });
  document.getElementById('btn-vf-mask').addEventListener('click', () => {
    if (!state.vfData || !state.vfData.mask_data_url) return;
    state.vfShowMask = !state.vfShowMask;
    document.getElementById('vf-img').src = state.vfShowMask
      ? state.vfData.mask_data_url
      : state.vfData.image_data_url;
  });

  document.getElementById('slider-tau').addEventListener('input', (e) => {
    state.thresholdCm = parseFloat(e.target.value);
    document.getElementById('val-tau').textContent = `${state.thresholdCm.toFixed(1)} cm`;
    updateErrorLegend();
    scheduleLiveEval();
  });

  document.getElementById('btn-open-photo-modal').addEventListener('click', openPhotoModal);
  document.getElementById('btn-open-table-modal').addEventListener('click', openTableModal);
  document.querySelectorAll('[data-close-modal]').forEach((btn) => {
    btn.addEventListener('click', () => {
      document.getElementById(btn.dataset.closeModal).hidden = true;
    });
  });
  document.querySelectorAll('.modal-backdrop').forEach((bg) => {
    bg.addEventListener('click', (e) => {
      if (e.target === bg) bg.hidden = true;
    });
  });

  const wipe = document.getElementById('modal-wipe-slider');
  const setWipe = (val) => {
    const pct = Number(val);
    document.getElementById('modal-wipe-clip').style.clipPath = `inset(0 ${100 - pct}% 0 0)`;
    document.getElementById('modal-wipe-handle').style.left = `${pct}%`;
    document.getElementById('modal-wipe-pct').textContent = `${pct}%`;
  };
  wipe.addEventListener('input', (e) => setWipe(e.target.value));
  setWipe(50);

  document.getElementById('btn-modal-fly-eval').addEventListener('click', () => {
    const evals = state.overview?.eval_frames || [];
    const idx = evals.findIndex((f) => String(f.frame_id) === String(state.selectedEvalFrameId));
    if (idx >= 0) {
      closeAllModals();
      onFrustumClickedIn3D('eval', idx);
    }
  });
}

// ---------------------------------------------------------------------------
// Formatters
// ---------------------------------------------------------------------------

function fmtSigned(v) {
  if (v == null || !Number.isFinite(v)) return '--';
  return (v >= 0 ? '+' : '') + v.toFixed(2);
}
function fmtDeg(v) {
  if (v == null || !Number.isFinite(v)) return '--';
  return (v >= 0 ? '+' : '') + v.toFixed(1) + '°';
}
function fmtCm(m) {
  return m == null || !Number.isFinite(m) ? '--' : `${(m * 100).toFixed(2)} cm`;
}
function fmtPct(r) {
  return r == null || !Number.isFinite(r) ? '--' : `${(r * 100).toFixed(1)}%`;
}
function fmtSec(s) {
  return s == null || !Number.isFinite(s) ? '--' : (s < 10 ? `${s.toFixed(2)} s` : `${s.toFixed(1)} s`);
}
function fmtNum(v, d = 2) {
  return v == null || !Number.isFinite(v) ? '--' : Number(v).toFixed(d);
}
function escapeHtml(s) {
  return String(s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
}

// ---------------------------------------------------------------------------
// Start
// ---------------------------------------------------------------------------

window.addEventListener('DOMContentLoaded', () => {
  viewport = new SpatialViewport(
    document.getElementById('webgl-canvas'),
    document.getElementById('viewport-container'),
  );
  bindUI();
  bootstrap(false);
});
