"""초음파 320빈 스펙트럼용 1D CNN 특징 추출기(선택적 CoordConv 포함) 정의 모듈.

역할 및 책임:
- 5단 1D Convolution 다운샘플링 블록(`Downsample`: Conv1d -> InstanceNorm1d -> GELU)과
  전역 평균 풀링(`AdaptiveAvgPool1d(1)`)을 통해 입력 `[B, 320]` 스펙트럼을
  `[B, n_filters * 16]` 차원의 고정 길이 임베딩 벡터로 사상하는 `Classifier` 네트워크를 구현한다.
- 주파수 위치 정보를 채널로 추가하는 `AddCoords1D`와 가중치 초기화 유틸리티 `init_weights`를 제공한다.

주요 연동 대상:
- `app.ai.worker_train`(학습), `app.ai.worker_infer`(추론), PyTorch(`torch.nn`).
"""

from __future__ import annotations

import torch
import torch.nn as nn


class AddCoords1D(nn.Module):
    """입력 1D 텐서 `[B, C, L]`에 `[-1, 1]` 정규화 위치 좌표 채널을 결합하는 CoordConv 보조 모듈."""

    def __call__(self, x):
        """배치 크기 `b`, 시퀀스 길이 `seq_len`에 맞춰 선형 좌표 채널을 생성해 채널 축(`dim=1`)에 붙인다."""
        b, _c, seq_len = x.shape
        coord = torch.arange(seq_len, device=x.device, dtype=torch.float32)
        coord = coord[None, None, :] / (seq_len - 1)
        coord = coord * 2.0 - 1.0
        coord = coord.repeat(b, 1, 1)
        return torch.cat([x, coord], dim=1)


class Downsample(nn.Module):
    """`Conv1d -> (선택적 InstanceNorm1d) -> GELU`로 구성된 1D 특징 추출 블록."""

    def __init__(self, in_channels, out_channels, kernel_size=4, stride=2, padding=1, instance_norm=True):
        """컨볼루션 채널·커널·스트라이드 및 인스턴스 정규화 적용 여부를 구성한다."""
        super().__init__()
        self.block = nn.Sequential(
            nn.Conv1d(
                in_channels=in_channels,
                out_channels=out_channels,
                kernel_size=kernel_size,
                stride=stride,
                padding=padding,
                bias=True,
            ),
        )
        if instance_norm:
            self.block.append(nn.InstanceNorm1d(out_channels))
        self.block.append(nn.GELU())

    def forward(self, x):
        """입력 1D 특징 맵을 다운샘플링·비선형 변환하여 반환한다."""
        return self.block(x)


def init_weights(net, init_type="normal", init_gain=0.02):
    """네트워크 내 Conv/Linear/BatchNorm 레이어 가중치를 지정 방식(`normal`/`xavier`/`kaiming`/`orthogonal`)으로 초기화한다."""
    def init_func(m):
        classname = m.__class__.__name__
        if hasattr(m, "weight") and (classname.find("Conv") != -1 or classname.find("Linear") != -1):
            if init_type == "normal":
                nn.init.normal_(m.weight.data, 0.0, init_gain)
            elif init_type == "xavier":
                nn.init.xavier_normal_(m.weight.data, gain=init_gain)
            elif init_type == "kaiming":
                nn.init.kaiming_normal_(m.weight.data, a=0, mode="fan_in")
            elif init_type == "orthogonal":
                nn.init.orthogonal_(m.weight.data, gain=init_gain)
            else:
                raise NotImplementedError(f"initialization method [{init_type}] is not implemented")
            if hasattr(m, "bias") and m.bias is not None:
                nn.init.constant_(m.bias.data, 0.0)
        elif classname.find("BatchNorm2d") != -1:
            nn.init.normal_(m.weight.data, 1.0, init_gain)
            nn.init.constant_(m.bias.data, 0.0)

    net.apply(init_func)


class Classifier(nn.Module):
    """초음파 320빈 스펙트럼을 `n_filters * 16` 차원 임베딩으로 인코딩하는 5단 1D CNN 백본."""

    def __init__(self, n_filters=10, coord_conv=False):
        """초기 필터 수(`n_filters`, 기본 추론/학습=20 -> 임베딩 320차원)와 CoordConv 사용 여부를 설정한다."""
        super().__init__()
        in_channels = 1
        if coord_conv:
            add_coords = AddCoords1D()
            in_channels += 1
        else:
            add_coords = nn.Identity()

        # 5단 Conv1d 블록(채널 1x -> 2x -> 4x -> 8x -> 16x 확장, 1~4단 stride=2로 길이 1/16 축소)
        self.block = nn.Sequential(
            add_coords,
            Downsample(in_channels=in_channels, out_channels=n_filters, instance_norm=False),
            Downsample(in_channels=n_filters, out_channels=n_filters * 2),
            Downsample(in_channels=n_filters * 2, out_channels=n_filters * 4),
            Downsample(in_channels=n_filters * 4, out_channels=n_filters * 8),
            Downsample(in_channels=n_filters * 8, out_channels=n_filters * 16, stride=1),
        )
        self.avgpool = nn.AdaptiveAvgPool1d((1))
        init_weights(self)

    def forward(self, x):
        """입력 `[B, seq_len]` 스펙트럼 배치를 `[B, n_filters * 16]` 임베딩 벡터로 변환한다."""
        b, seq_len = x.shape
        x = x.reshape([b, 1, seq_len])
        x = self.block(x)
        x = self.avgpool(x)
        return x.view(b, -1)
