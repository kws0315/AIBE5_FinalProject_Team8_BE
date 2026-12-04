package com.Rootin.domain.user.service;

import com.Rootin.domain.auth.repository.RefreshTokenRepository;
import com.Rootin.domain.til.entity.PostStatus;
import com.Rootin.domain.til.repository.TilRepository;
import com.Rootin.domain.user.dto.PasswordChangeRequest;
import com.Rootin.domain.user.dto.UserMeResponse;
import com.Rootin.domain.user.dto.UserUpdateRequest;
import com.Rootin.domain.user.entity.ENUM.Provider;
import com.Rootin.domain.user.entity.User;
import com.Rootin.domain.user.repository.UserRepository;
import com.Rootin.global.exception.CustomException;
import com.Rootin.global.exception.ErrorCode;
import com.Rootin.global.s3.S3Service;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class UserService {

    private final UserRepository userRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final TilRepository tilRepository;
    private final PasswordEncoder passwordEncoder;
    private final S3Service s3Service;

    /**
     * 인증된 유저의 기본 정보를 반환한다.
     *
     * JwtAuthenticationFilter가 DB 조회 없이 JwtUserDetails만 설정하므로,
     * 최신 정보를 보장하기 위해 userId로 DB에서 직접 조회한다.
     *
     * @param userId JWT 클레임에서 추출한 사용자 ID
     * @return UserMeResponse
     */
    @Transactional(readOnly = true)
    public UserMeResponse getUserMe(Long userId) {
        UserRepository.UserMeProjection user = userRepository.findUserMeById(userId, PostStatus.PUBLISHED.name())
                .orElseThrow(() -> CustomException.notFound("사용자를 찾을 수 없습니다."));
        return UserMeResponse.builder()
                .id(user.getId())
                .email(user.getEmail())
                .nickname(user.getNickname())
                .profileImageUrl(s3Service.generatePresignedGetUrl(user.getProfileImageUrl()))
                .bio(user.getBio())
                .point(user.getPoint() != null ? user.getPoint() : 0)
                .provider(user.getProvider())
                .tilCount(user.getTilCount() != null ? user.getTilCount() : 0)
                .createdAt(user.getCreatedAt())
                .build();
    }

    /**
     * 회원 탈퇴 (소프트 딜리트)
     *
     * 처리 흐름:
     *   1. userId로 유저 조회
     *   2. deactivate() 호출 — isDeleted=true, deletedAt=now() 기록
     *   3. Refresh Token 전체 삭제 — 이후 토큰 갱신 불가
     *
     * 30일 후 스케줄러에 의해 영구 삭제된다.
     *
     * @param userId JWT 클레임에서 추출한 사용자 ID
     */
    @Transactional
    public void deleteUser(Long userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> CustomException.notFound("사용자를 찾을 수 없습니다."));
        user.deactivate();
        refreshTokenRepository.deleteByUserId(userId);
    }

    /**
     * 비밀번호 변경
     *
     * 처리 흐름:
     *   1. userId로 유저 조회
     *   2. 소셜 로그인(GOOGLE) 유저는 변경 불가 — 403 반환
     *   3. 현재 비밀번호 BCrypt 검증 — 불일치 시 400 반환
     *   4. newPassword / confirmPassword 일치 확인 — 불일치 시 400 반환
     *   5. 새 비밀번호 encode 후 저장
     *
     * @param userId  JWT 클레임에서 추출한 사용자 ID
     * @param request 현재 비밀번호, 새 비밀번호, 확인 비밀번호
     */
    @Transactional
    public void changePassword(Long userId, PasswordChangeRequest request) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> CustomException.notFound("사용자를 찾을 수 없습니다."));

        if (user.getProvider() != Provider.LOCAL) {
            throw CustomException.forbidden("소셜 로그인 사용자는 비밀번호를 변경할 수 없습니다.");
        }

        if (!passwordEncoder.matches(request.getCurrentPassword(), user.getPassword())) {
            throw CustomException.of(ErrorCode.INVALID_PASSWORD);
        }

        user.updatePassword(passwordEncoder.encode(request.getNewPassword()));
    }

    @Transactional
    public UserMeResponse updateUserMe(Long userId, UserUpdateRequest request) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> CustomException.notFound("사용자를 찾을 수 없습니다."));

        String newNickname = request.getNickname();
        if (!user.getNickname().equals(newNickname) && userRepository.existsByNickname(newNickname)) {
            throw CustomException.of(ErrorCode.DUPLICATE_NICKNAME);
        }

        user.updateProfile(newNickname, request.getBio(), request.getProfileImageUrl());

        try {
            userRepository.flush();
        } catch (DataIntegrityViolationException e) {
            throw CustomException.of(ErrorCode.DUPLICATE_NICKNAME);
        }

        long tilCount = tilRepository.countByUserIdAndStatus(userId, PostStatus.PUBLISHED);
        return UserMeResponse.of(user, tilCount, s3Service);
    }
}
