"""1D CoordConv CNN 특징 추출기 및 ProtoNet (ai_server_ultrasonic 이식)."""

from __future__ import annotations

import torch
import torch.nn as nn


class AddCoords1D(nn.Module):
    def __call__(self, x):
        b, _c, seq_len = x.shape
        coord = torch.arange(seq_len, device=x.device, dtype=torch.float32)
        coord = coord[None, None, :] / (seq_len - 1)
        coord = coord * 2.0 - 1.0
        coord = coord.repeat(b, 1, 1)
        return torch.cat([x, coord], dim=1)


class Downsample(nn.Module):
    def __init__(self, in_channels, out_channels, kernel_size=4, stride=2, padding=1, instance_norm=True):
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
        return self.block(x)


def init_weights(net, init_type="normal", init_gain=0.02):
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
    def __init__(self, n_filters=10, coord_conv=False):
        super().__init__()
        in_channels = 1
        if coord_conv:
            add_coords = AddCoords1D()
            in_channels += 1
        else:
            add_coords = nn.Identity()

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
        b, seq_len = x.shape
        x = x.reshape([b, 1, seq_len])
        x = self.block(x)
        x = self.avgpool(x)
        return x.view(b, -1)
