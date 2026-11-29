"""Presets for Android audio output routes.

Revision ID: 7a41de9c83f2
Revises: 2e7c9a4d6b81
"""
from typing import Sequence, Union

from alembic import op
import sqlalchemy as sa


revision: str = '7a41de9c83f2'
down_revision: Union[str, None] = '2e7c9a4d6b81'
branch_labels: Union[str, Sequence[str], None] = None
depends_on: Union[str, Sequence[str], None] = None


def upgrade() -> None:
    op.create_table(
        'android_eq_route_presets',
        sa.Column('user_id', sa.Integer(), nullable=False),
        sa.Column('route_key', sa.String(length=191), nullable=False),
        sa.Column('route_label', sa.String(length=128), nullable=True),
        sa.Column('preset_id', sa.Integer(), nullable=False),
        sa.Column('created_at', sa.DateTime(), nullable=False),
        sa.Column('updated_at', sa.DateTime(), nullable=False),
        sa.ForeignKeyConstraint(['user_id'], ['users.id'], ondelete='CASCADE'),
        sa.ForeignKeyConstraint(['preset_id'], ['equalizer_presets.id'], ondelete='CASCADE'),
        sa.PrimaryKeyConstraint('user_id', 'route_key'),
        sa.UniqueConstraint('user_id', 'route_key', name='uq_android_eq_route_presets_user_route'),
    )


def downgrade() -> None:
    op.drop_table('android_eq_route_presets')
