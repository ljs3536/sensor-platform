# 오픈소스 소프트웨어 고지 (Third-Party Notices)

이 제품(통합 센서 모니터링·진단 플랫폼)에는 아래 오픈소스 소프트웨어가 포함되어 있거나, 함께 배포되는 컨테이너 이미지 안에서 실행됩니다.
각 소프트웨어의 저작권은 해당 저작권자에게 있으며, 표시된 라이선스 조건에 따라 사용합니다.
라이선스 전문은 각 프로젝트 저장소 또는 배포 패키지 안의 `LICENSE`·`NOTICE` 파일에서 확인할 수 있습니다.

- 기준: 2026-12-22, 운영 컨테이너 이미지에 실제로 설치된 버전
- 라이선스 표기: [SPDX](https://spdx.org/licenses/) 식별자
- 라이선스 키, 사용자 인증, 유료 구독이 필요한 구성 요소는 없습니다.

---

## 1. 라이선스 조건 요약

| 라이선스 | 주요 의무 |
| :--- | :--- |
| MIT, BSD-2/3-Clause, ISC, 0BSD, Zlib, PSF-2.0, CC0-1.0, MIT-0 | 저작권·라이선스 문구 고지 |
| Apache-2.0 | 저작권·라이선스 문구 고지, 해당 프로젝트에 `NOTICE` 파일이 있으면 그 내용도 고지 |
| LGPL-2.1 | 라이브러리를 수정하지 않고 동적으로 사용합니다. 라이브러리 소스 입수 경로를 고지하고, 사용자가 라이브러리를 교체할 수 있어야 합니다. |
| EPL-1.0, EPL-2.0, MPL-2.0 | 해당 라이브러리 파일을 수정해서 배포할 때만 수정한 부분의 소스를 공개합니다. 수정하지 않고 사용합니다. |
| GPL-2.0 (MariaDB 서버), GPL-2.0 WITH Classpath-exception-2.0 (Java 런타임) | 별도 프로그램으로 실행하며 수정하지 않습니다. 이 제품의 소스 코드에는 공개 의무가 생기지 않습니다. 요청이 있으면 해당 오픈소스의 소스 입수 경로를 안내합니다. |

복수 라이선스(`A OR B`)인 경우 이 제품은 제약이 적은 쪽을 선택해 사용합니다.

---

## 2. 실행 환경 (컨테이너 이미지)

| 구성 요소 | 버전 | 라이선스 | 용도 | 소스 |
| :--- | :--- | :--- | :--- | :--- |
| MariaDB Server | 11.8 | GPL-2.0-only | 데이터베이스 서버 | https://github.com/MariaDB/server |
| Eclipse Mosquitto | 2.1 | EPL-2.0 OR BSD-3-Clause (EDL-1.0) | MQTT 브로커 | https://github.com/eclipse-mosquitto/mosquitto |
| Eclipse Temurin JRE | 17 | GPL-2.0-only WITH Classpath-exception-2.0 | `spring-api` Java 실행 환경 | https://github.com/adoptium |
| Python | 3.11 | PSF-2.0 | `sensor-ingestor`, `sensor-ai` 실행 환경 | https://www.python.org |
| Debian (python:3.11-slim 기반), Alpine Linux (JRE 기반) | — | 패키지별 상이 (GPL·LGPL·MIT 등) | 컨테이너 기본 OS | https://www.debian.org, https://alpinelinux.org |

빌드에만 쓰고 배포 이미지에는 들어가지 않는 도구: Maven 3.9, Node.js 22, TypeScript, Vite.

---

## 3. `backend-spring` (spring-api, Java)

| 구성 요소 | 버전 | 라이선스 |
| :--- | :--- | :--- |
| Spring Boot (spring-boot, autoconfigure, jarmode-tools) | 3.3.6 | Apache-2.0 |
| Spring Framework (core, beans, context, aop, expression, jcl, web, webmvc, websocket, messaging, jdbc, tx) | 6.1.15 | Apache-2.0 |
| Spring Security (core, config, web, crypto) | 6.3.5 | Apache-2.0 |
| Spring Session (core, jdbc) | 3.3.3 | Apache-2.0 |
| Apache Tomcat Embed (core, el, websocket) | 10.1.33 | Apache-2.0 |
| MyBatis | 3.5.17 | Apache-2.0 |
| MyBatis Spring / Spring Boot Starter / Autoconfigure | 3.0.4 | Apache-2.0 |
| Flyway Community (core, mysql) | 10.10.0 | Apache-2.0 |
| MariaDB Connector/J (mariadb-java-client) | 3.3.3 | LGPL-2.1-or-later |
| HikariCP | 5.1.0 | Apache-2.0 |
| Jackson (core, databind, annotations, datatype-jdk8, datatype-jsr310, module-parameter-names, dataformat-toml) | 2.17.3 | Apache-2.0 |
| Hibernate Validator | 8.0.1.Final | Apache-2.0 |
| Jakarta Validation API | 3.0.2 | Apache-2.0 |
| Jakarta Annotation API | 2.1.1 | EPL-2.0 OR GPL-2.0-only WITH Classpath-exception-2.0 |
| JBoss Logging | 3.5.3.Final | Apache-2.0 |
| ClassMate | 1.7.0 | Apache-2.0 |
| Logback (classic, core) | 1.5.12 | EPL-1.0 OR LGPL-2.1-only |
| SLF4J (api, jul-to-slf4j, jcl-over-slf4j) | 2.0.16 | MIT (jcl-over-slf4j: Apache-2.0) |
| Apache Log4j (api, to-slf4j) | 2.23.1 | Apache-2.0 |
| SnakeYAML | 2.2 | Apache-2.0 |
| Micrometer (commons, observation) | 1.13.8 | Apache-2.0 |
| Gson | 2.10.1 | Apache-2.0 |
| Caffeine | 3.1.8 | Apache-2.0 |
| Error Prone Annotations | 2.21.1 | Apache-2.0 |
| Checker Qual | 3.32.0 | MIT |
| Waffle JNA | 3.3.0 | MIT |
| JNA, JNA Platform | 5.13.0 | LGPL-2.1-or-later OR Apache-2.0 |
| JTransforms | 3.1 | BSD-2-Clause |
| JLargeArrays | 1.5 | BSD-2-Clause |
| Apache Commons Math | 3.5 | Apache-2.0 |

컴파일·테스트에만 쓰고 배포 jar에는 들어가지 않음: Lombok(MIT), H2 Database(MPL-2.0 OR EPL-1.0), Spring Boot Test·Spring Security Test(Apache-2.0)와 그 하위 테스트 라이브러리.

---

## 4. `frontend-react` (웹 화면, 배포 jar의 정적 파일에 포함)

| 구성 요소 | 버전 | 라이선스 |
| :--- | :--- | :--- |
| React, React DOM | 18.3.1 | MIT |
| scheduler | 0.23.2 | MIT |
| React Router, React Router DOM | 6.30.6 | MIT |
| @remix-run/router | 1.23.4 | MIT |
| Chart.js | 4.6.3 | MIT |
| @kurkle/color | 0.6.6 | MIT |
| loose-envify | 1.4.0 | MIT |
| js-tokens | 4.0.0 | MIT |

빌드에만 쓰는 개발 의존성(Vite, TypeScript, @vitejs/plugin-react, @types/* 등 약 110개)은 MIT·Apache-2.0·ISC·BSD 라이선스이며 화면 파일에 포함되지 않습니다. 그중 `caniuse-lite`(CC-BY-4.0)는 빌드 도구가 참고하는 데이터로, 배포물에 들어가지 않습니다.

---

## 5. `sensor-ingestor` (Python)

| 구성 요소 | 버전 | 라이선스 |
| :--- | :--- | :--- |
| FastAPI | 0.168.3 | MIT |
| Starlette | 1.11.2 | BSD-3-Clause |
| Pydantic, pydantic-core | 2.14.4 / 2.50.5 | MIT |
| Uvicorn | 0.58.0 | BSD-3-Clause |
| uvloop | 0.24.0 | MIT OR Apache-2.0 |
| httptools | 0.9.0 | MIT |
| websockets | 17.4 | BSD-3-Clause |
| watchfiles | 1.3.0 | MIT |
| python-dotenv | 1.2.4 | BSD-3-Clause |
| PyYAML | 6.0.5 | MIT |
| h11 | 0.16.0 | MIT |
| anyio | 4.16.0 | MIT |
| click | 8.5.1 | BSD-3-Clause |
| idna | 3.22 | BSD-3-Clause |
| annotated-types, annotated-doc, typing-inspection | 0.8.0 / 0.0.7 / 0.4.5 | MIT |
| typing_extensions | 4.16.0 | PSF-2.0 |
| paho-mqtt | 2.2.0 | EPL-2.0 OR BSD-3-Clause (EDL-1.0) |
| PyMySQL | 1.2.4 | MIT |
| cryptography | 51.0.1 | Apache-2.0 OR BSD-3-Clause |
| cffi | 2.1.1 | MIT-0 |
| pycparser | 3.12 | BSD-3-Clause |
| NumPy | 2.4.6 | BSD-3-Clause (번들 구성 요소: 0BSD, MIT, Zlib, CC0-1.0) |
| opentelemetry-api | 1.46.2 | Apache-2.0 |
| packaging | 26.4 | Apache-2.0 OR BSD-2-Clause |
| pip, setuptools, wheel | 24.0 / 79.0.1 / 0.46.3 | MIT |

---

## 6. `sensor-ai` (Python)

`sensor-ingestor`와 같은 웹 서버 구성 요소(FastAPI, Starlette, Pydantic, Uvicorn 등, 버전 동일)에 더해 아래를 사용합니다.

| 구성 요소 | 버전 | 라이선스 |
| :--- | :--- | :--- |
| PyTorch (CPU 빌드) | 2.16.0+cpu | BSD-3-Clause (번들 구성 요소: Apache-2.0, Apache-2.0 WITH LLVM-exception, BSD-2-Clause 등) |
| Lightning, PyTorch Lightning | 2.6.6 | Apache-2.0 |
| lightning-utilities | 0.15.3 | Apache-2.0 |
| TorchMetrics | 1.9.0 | Apache-2.0 |
| SciPy | 1.17.1 | BSD-3-Clause |
| NumPy | 2.4.6 | BSD-3-Clause |
| SymPy | 1.14.0 | BSD-3-Clause |
| mpmath | 1.3.0 | BSD-3-Clause |
| NetworkX | 3.6.1 | BSD-3-Clause |
| Jinja2 | 3.1.6 | BSD-3-Clause |
| MarkupSafe | 3.0.3 | BSD-3-Clause |
| fsspec | 2026.9.0 | BSD-3-Clause |
| filelock | 4.6.1 | MIT |
| tqdm | 4.70.2 | MPL-2.0 AND MIT |
| aiohttp | 3.14.5 | Apache-2.0 AND MIT |
| aiohappyeyeballs | 2.7.1 | PSF-2.0 |
| aiosignal, frozenlist, multidict, propcache, yarl | 1.4.0 / 1.8.0 / 7.3.0 / 0.5.4 / 1.25.1 | Apache-2.0 |
| attrs | 26.1.0 | MIT |

---

## 7. 이 목록을 갱신하는 방법

의존성 버전을 올리거나 라이브러리를 추가하면 이 파일도 함께 고칩니다. 운영 컨테이너에서 실제 목록을 뽑는 명령은 아래와 같습니다.

```bash
# Python (sensor-ingestor, sensor-ai)
docker exec sensor-ai python -c "import importlib.metadata as m; [print(d.metadata['Name'], d.version, d.metadata.get('License-Expression') or d.metadata.get('License')) for d in m.distributions()]"

# Java (spring-api jar에 포함된 라이브러리)
docker exec sensor-spring-api sh -c 'unzip -l /app/app.jar | grep BOOT-INF/lib'

# 웹 화면 (배포에 포함되는 패키지만)
cd frontend-react && node -e 'const l=require("./package-lock.json").packages;for(const[k,v]of Object.entries(l))if(k&&!v.dev)console.log(k,v.version,v.license)'
```
