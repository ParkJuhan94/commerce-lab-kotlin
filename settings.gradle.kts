rootProject.name = "commerce-lab-kotlin"

// 실행 단위 모듈: 커머스 도메인(commerce-domain)과 그 위의 실행 앱. labs는 도메인을 가져다 쓰는 실험이다
include("commerce-domain")
include("commerce-application")
include("commerce-query")
include("commerce-api")
include("commerce-batch")
include("coupon-issue")
project(":coupon-issue").projectDir = file("labs/coupon-issue")
