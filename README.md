# COBBLEVERSE Boot Optimizer

**한국어** | [English](README.en.md)

Minecraft 1.21.1 (Fabric) / COBBLEVERSE 1.8.1 환경의 **부팅 속도**와 **기존 싱글플레이 월드 진입 속도**를 최적화하는 Java Agent(`boot.jar`) + 자동 설치 Fabric 모드입니다.

---

## 최적화 전후 비교 (E2E 실측)

> **v35 측정 환경**: Windows 11, Ryzen 7 7800X3D, RTX 3080, GraalVM JDK 21, Fabric Loader 0.20.1, COBBLEVERSE 1.8.1 (139+ 모드, Iris 셰이더 활성화)

| 측정 구간 | 최적화 전 | 최적화 후 (웜 캐시) | 단축률 |
| :--- | ---: | ---: | ---: |
| **클라이언트 부팅 (ModernFix 기준)** | `64.67s` | **`~20.1s`** | **-68.9%** |
| **기존 싱글플레이 월드 진입 (`Open → Joined`)** | `13.43s` | **`~8.5s`** | **-36.7%** |
| **플레이 가능 시점 (Iris Overworld 셰이더 포함)** | `16.90s` | **`~10.0s`** | **-40.8%** |

- 첫 실행 시 캐시(`config/boot_mixin_cache.bin`, `config/boot_iris_glsl_cache.bin`, `config/boot_iris_jcpp_cache.bin`)가 자동 생성되며, 다음 실행에서 재사용됩니다.
- Mixin 캐시는 형식, 모드 구성 또는 관련 설정이 바뀌면 다시 생성됩니다.

---

## 설치 및 사용 방법

1. [Releases](../../releases)에서 `cobbleverse-boot-optimizer-1.0.0.jar`를 다운로드해 인스턴스의 `minecraft/mods/` 폴더에 넣습니다. 기존 버전은 교체합니다.
2. 게임을 **1회 실행**하면 모드 초기화 시점에 자동으로 `minecraft/config/boot.jar`가 생성됩니다.
3. 런처(PrismLauncher 등)의 **JVM 인자(Java Arguments)** 에 아래 옵션을 추가하고 다시 실행합니다:
   ```text
   -Xverify:none -javaagent:config/boot.jar
   ```

기존 에이전트를 업데이트할 때는 게임을 종료한 상태에서 모드 JAR 안의 `META-INF/boot.jar`를 `config/boot.jar`로 교체합니다. 서버에서도 동일한 에이전트와 JVM 인자를 사용할 수 있습니다.

---

## 주요 최적화 기능 (대분류별 펼치기)

<details>
<summary><strong>1. 클래스 로딩 &amp; Mixin 바이트코드 캐싱</strong></summary>

- **Mixin 변환 캐시 (`BMX5`, `config/boot_mixin_cache.bin`)**:
  - Fabric/Sponge Mixin의 런타임 바이트코드 변환 결과를 디스크에 캐싱하고, 다음 실행에서 Fabric이 클래스를 요청할 때 재사용합니다.
  - 실행마다 랜덤 해시 접미사가 바뀌는 `@ModifyArgs`, `LocalRefImpl`, `$md$`, `mixinextras$bridge$` 패턴은 캐시에서 자동 제외해 런타임 `NoSuchMethodError`를 원천 차단합니다.
  - 부팅 후 월드 진입 시 새로 로딩되는 클래스도 증분 저장(Incremental save)합니다.

</details>

<details>
<summary><strong>2. Cobblemon 리소스 &amp; Showdown 엔진 최적화</strong></summary>

- **GraalJS Showdown 백그라운드 사전 예열**:
  - 부팅 도중 백그라운드 스레드에서 GraalJS Showdown 런타임을 미리 초기화해 월드 진입 시 Showdown 대기 시간을 제거합니다.
  - `checkAccess` 메모리 인덱스화 및 불필요한 더미 배틀 생략으로 초기화 오버헤드를 줄입니다.
- **애니메이션 &amp; 모델 병렬 로딩**:
  - `BedrockAnimationRepository`(13,500+ 애니메이션)와 `VaryingModelRepository`를 12스레드 병렬로 읽기/파싱합니다.
  - `reloadCodedAssets`를 리소스 리로드 단계와 백그라운드로 중첩 실행합니다.
- **Cobblemon 서버 데이터팩 리로드 병렬화**:
  - `ServerResourceReloader`를 prepare 단계로 앞당겨 중첩 실행하고, `JsonDataRegistry`(1,025종 포켓몬·기술·특성 등)를 12스레드 병렬 파싱합니다.
  - `SpawnPool.onServerLoad`를 병렬 처리합니다.

</details>

<details>
<summary><strong>3. 월드 진입 &amp; 데이터팩 로딩 가속</strong></summary>

- **바닐라 `JsonDataLoader` 12스레드 병렬화**:
  - 레시피(9,800+), 발전과제(7,900+), 루트 테이블(8,400+) JSON 읽기·파싱을 멀티스레드로 가속합니다.
- **RCTmod 트레이너 사전 프리페치 &amp; 병렬 로딩**:
  - 1,700+ 트레이너 JSON 및 NPC 변환을 백그라운드 프리페치 + 12스레드 병렬 로딩으로 단축합니다 (`~2.9s → ~0.3s`).
- **Cobblemon Raid Dens 병렬 로딩**:
  - 19,000+ 레이드 보스 데이터를 멀티스레드로 로드합니다 (`~35ms`).
- **비동기 RSA KeyPair 사전 생성**:
  - 통합 서버 시작 시 블로킹되는 RSA 키 생성을 백그라운드에서 미리 수행합니다.

</details>

<details>
<summary><strong>4. 그래픽·셰이더 &amp; UI 지연 초기화</strong></summary>

- **Iris 셰이더 GLSL / JCPP 영구 디스크 캐시**:
  - `config/boot_iris_glsl_cache.bin`, `config/boot_iris_jcpp_cache.bin`에 셰이더 전처리·변환 결과를 저장해 Overworld 파이프라인 생성 시간을 크게 줄입니다 (`~3.35s → ~1.25s`).
  - 부팅 중 불필요한 `Iris.loadShaderpack()`을 월드 진입 또는 셰이더 설정 화면 진입 시점으로 지연합니다.
- **MoreCulling 셰이프 캐시 지연 초기화**:
  - 부팅 시 일괄 생성하던 블록 셰이프 캐시를 실제 필요 시점(lazy on-demand)으로 미룹니다.
- **SplashOverlay 빠른 페이드아웃 &amp; 보조 스레드 오프로딩**:
  - 로딩 완료 후 스플래시 화면 페이드아웃 지연을 제거하고, EMF 애니메이션·Jankson 직렬화 등 일부 무거운 초기화 작업을 오프로딩합니다.

</details>

---

## 직접 빌드 (Windows PowerShell)

JDK 21 이상을 설치하고 `JAVA_HOME` 또는 `PATH`에 설정합니다. 스크립트는 Maven Central과 Fabric Maven에서 지정한 버전의 빌드 의존성을 다운로드하고 SHA-256을 확인합니다.

```powershell
.\build.ps1
```

다른 JDK를 지정하려면 `-JdkBin`에 해당 JDK의 `bin` 경로를 전달합니다. 오프라인에서는 필요한 파일이 들어 있는 PrismLauncher `libraries` 경로를 `-PrismLibs`로 지정할 수 있습니다.

빌드 결과물은 `dist/cobbleverse-boot-optimizer-1.0.0.jar` 및 `dist/boot.jar`에 생성됩니다.
