package kr.co.prot.api;

import java.util.TimeZone;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ProtApiApplication {

	public static void main(String[] args) {
		pinTimeZone();
		quietForManualRun(args);
		SpringApplication.run(ProtApiApplication.class, args);
	}

	/** 손으로 돌리는 명령(--prot.erasures.run)은 웹 포트를 열지 않고 정기 작업도 켜지 않는다. 시스템 속성이라 환경 파일의 값보다 앞선다 */
	static void quietForManualRun(String[] args) {
		if (java.util.Arrays.stream(args).anyMatch(a -> a.startsWith("--prot.erasures.run="))) {
			System.setProperty("server.port", "-1");
			System.setProperty("prot.scheduler.enabled", "false");
		}
	}

	/**
	 * 이 서비스의 시각은 모두 서울이다 (DB 의 날짜·시각 열, 응답 형식). JAVA_OPTS 에 -Duser.timezone 이 빠져도(systemd 환경 파일, UTC 서버) 어긋나지 않게 JVM 기본 시간대를
	 * 서울로 고정한다. Spring, JDBC 가 시간대를 읽기 전에, 첫 줄에서 부른다.
	 */
	static void pinTimeZone() {
		TimeZone.setDefault(TimeZone.getTimeZone("Asia/Seoul"));
		LoggerFactory.getLogger(ProtApiApplication.class).info("JVM 기본 시간대를 {} 로 고정함", TimeZone.getDefault().getID());
	}

}
