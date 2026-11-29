"""User equalizer presets and settings.

Revision ID: 2e7c9a4d6b81
Revises: 9c4e2a7b1d60
"""
from typing import Sequence, Union

from alembic import op
import sqlalchemy as sa


revision: str = '2e7c9a4d6b81'
down_revision: Union[str, None] = '9c4e2a7b1d60'
branch_labels: Union[str, Sequence[str], None] = None
depends_on: Union[str, Sequence[str], None] = None


def upgrade() -> None:
    op.create_table(
        'equalizer_presets',
        sa.Column('id', sa.Integer(), nullable=False),
        sa.Column('user_id', sa.Integer(), nullable=False),
        sa.Column('name', sa.String(length=128), nullable=False),
        sa.Column('bands', sa.JSON(), nullable=False),
        sa.Column('created_at', sa.DateTime(), nullable=False),
        sa.Column('updated_at', sa.DateTime(), nullable=False),
        sa.ForeignKeyConstraint(['user_id'], ['users.id'], ondelete='CASCADE'),
        sa.PrimaryKeyConstraint('id'),
        sa.UniqueConstraint('user_id', 'name', name='uq_equalizer_presets_user_name'),
    )
    op.create_index('ix_equalizer_presets_user_id', 'equalizer_presets', ['user_id'], unique=False)
    op.create_table(
        'user_eq_settings',
        sa.Column('user_id', sa.Integer(), nullable=False),
        sa.Column('enabled', sa.Boolean(), nullable=False),
        sa.Column('bands', sa.JSON(), nullable=False),
        sa.Column('active_preset_id', sa.Integer(), nullable=True),
        sa.Column('updated_at', sa.DateTime(), nullable=False),
        sa.ForeignKeyConstraint(['user_id'], ['users.id'], ondelete='CASCADE'),
        sa.ForeignKeyConstraint(['active_preset_id'], ['equalizer_presets.id'], ondelete='SET NULL'),
        sa.PrimaryKeyConstraint('user_id'),
    )


def downgrade() -> None:
    op.drop_table('user_eq_settings')
    op.drop_index('ix_equalizer_presets_user_id', table_name='equalizer_presets')
    op.drop_table('equalizer_presets')
